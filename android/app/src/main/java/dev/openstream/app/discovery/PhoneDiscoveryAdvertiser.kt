package dev.openstream.app.discovery

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.text.format.Formatter
import android.util.Log
import dev.openstream.app.control.CameraControlServer
import dev.openstream.app.encoder.advertisedMimeType
import dev.openstream.app.network.LocalNetworks
import dev.openstream.app.stream.StreamConfig
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class PhoneDiscoveryAdvertiser(
    private val context: Context,
    private val config: StreamConfig,
    private val port: Int,
    private val busyProvider: () -> Boolean,
    private val reservedByProvider: () -> String? = { null },
    private val selectedObsHostProvider: () -> String? = { null },
    private val knownObsHostsProvider: () -> List<String> = { emptyList() },
    private val controlReadyProvider: () -> Boolean,
    /** Nothing is sent while the person has this phone disconnected. */
    private val openProvider: () -> Boolean = { true },
    private val portIdProvider: () -> String = { "" },
) {
    private val networks = LocalNetworks(context)
    private val running = AtomicBoolean(false)
    @Volatile private var pendingRestart = false
    @Volatile private var worker: Thread? = null

    /** Tells the computer that holds this phone that it left. [proof] shows that the phone sent it. */
    data class Goodbye(val portId: String, val proof: String)

    fun start() {
        if (!openProvider() || running.get()) return
        if (worker?.isAlive == true) {
            pendingRestart = true
            return
        }
        if (!running.compareAndSet(false, true)) return
        pendingRestart = false
        worker = Thread(::run, "OpenStreamPhoneAdvertiser").apply {
            isDaemon = true
            start()
        }
    }

    /** With a [goodbye], OBS is told that this phone is gone, so it stops asking for it. */
    fun stop(goodbye: Goodbye? = null) {
        pendingRestart = false
        running.set(false)
        val thread = worker
        thread?.interrupt()
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(STOP_TIMEOUT_MS) }
                .onFailure { Thread.currentThread().interrupt() }
        }
        if (worker === thread && thread?.isAlive != true) worker = null
        if (goodbye != null) runCatching { say(goodbye) }.onFailure { Log.w(TAG, "Could not tell OBS this phone left", it) }
    }

    private fun say(goodbye: Goodbye) {
        val payload = closedPayload(instanceId(), goodbye)
        DatagramSocket().use { socket ->
            socket.broadcast = true
            // A few copies, because broadcasts are easily lost on Wi-Fi.
            repeat(GOODBYE_COUNT) { sent ->
                if (sent > 0) Thread.sleep(GOODBYE_INTERVAL_MS)
                sendRound(socket) { _, _, _ -> payload }
            }
        }
    }

    private fun instanceId(): String {
        val preferences = context.applicationContext.getSharedPreferences(
            INSTANCE_PREFERENCES,
            Context.MODE_PRIVATE,
        )
        return loadOrCreateInstanceId(
            existingId = preferences.getString(INSTANCE_ID_KEY, null),
            persist = { id -> preferences.edit().putString(INSTANCE_ID_KEY, id).commit() },
            create = { UUID.randomUUID().toString() },
        )
    }

    private fun run() {
        val instanceId = runCatching { instanceId() }.getOrElse { error ->
            Log.e(TAG, "Could not load persistent phone discovery identity", error)
            finishWorkerAndRestart()
            return
        }
        val socket = runCatching {
            DatagramSocket().apply { broadcast = true }
        }.getOrElse {
            finishWorkerAndRestart()
            return
        }
        try {
            var beaconsSent = 0
            while (running.get() && openProvider()) {
                if (!controlReadyProvider()) {
                    Thread.sleep(CONTROL_READY_POLL_MS)
                    continue
                }
                sendRound(socket) { host, transport, hotspot ->
                    beaconPayload(instanceId, host ?: localWifiAddress().orEmpty(), transport, hotspot)
                }
                beaconsSent += 1
                val sleepMs = if (beaconsSent < INITIAL_BURST_COUNT) {
                    INITIAL_BURST_INTERVAL_MS
                } else {
                    STEADY_BEACON_INTERVAL_MS
                }
                Thread.sleep(sleepMs)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            socket.close()
            finishWorkerAndRestart()
        }
    }

    /** Sends one round of beacons. [payload] gets the address, transport and hotspot state of each route. */
    private fun sendRound(socket: DatagramSocket, payload: (String?, String?, Boolean) -> String) {
        val links = networks.links()
        val endpoints = UsbNetworkSupport.collectIpv4Endpoints().filterNot {
            LocalNetworks.linkFor(it.hostAddress, links)?.cellular == true
        }
        val selectedHost = selectedObsHostProvider()?.trim()?.takeIf { it.isNotEmpty() }
        val knownHosts = listOfNotNull(selectedHost) + knownObsHostsProvider()
        var sentSelectedHost = false
        if (endpoints.isNotEmpty()) {
            endpoints.forEach { endpoint ->
                val link = LocalNetworks.linkFor(endpoint.hostAddress, links)
                val bytes = payload(
                    endpoint.hostAddress,
                    if (endpoint.isUsb) UsbNetworkSupport.TRANSPORT_USB else UsbNetworkSupport.TRANSPORT_WIFI,
                    LocalNetworks.isHotspot(endpoint, links),
                ).toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    MulticastSocket(InetSocketAddress(endpoint.hostAddress, 0)).use { ifaceSocket ->
                        ifaceSocket.broadcast = true
                        if (link != null && LocalNetworks.needsBinding(link)) {
                            runCatching { link.network?.bindSocket(ifaceSocket) }
                        }
                        fun send(host: String): Boolean = runCatching {
                            ifaceSocket.send(
                                DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), DISCOVERY_PORT),
                            )
                        }.isSuccess
                        endpoint.broadcastAddress?.let(::send)
                        endpoint.networkInterface?.let { iface ->
                            runCatching { ifaceSocket.networkInterface = iface }
                                .onSuccess { send(DISCOVERY_MULTICAST_ADDRESS) }
                        }
                        // Some hotspots drop broadcasts, so also contact computers directly.
                        LocalNetworks.directHosts(endpoint, link, knownHosts).forEach { host ->
                            if (send(host) && host == selectedHost) sentSelectedHost = true
                        }
                    }
                }
            }
            if (selectedHost != null && !sentSelectedHost) {
                val bytes = payload(null, null, false).toByteArray(StandardCharsets.UTF_8)
                runCatching {
                    socket.send(
                        DatagramPacket(
                            bytes,
                            bytes.size,
                            InetAddress.getByName(selectedHost),
                            DISCOVERY_PORT,
                        ),
                    )
                }
            }
        } else {
            val bytes = payload(null, null, false).toByteArray(StandardCharsets.UTF_8)
            val destinations = linkedSetOf(
                InetAddress.getByName("255.255.255.255"),
                InetAddress.getByName(DISCOVERY_MULTICAST_ADDRESS),
            )
            selectedHost?.let { host ->
                runCatching { destinations += InetAddress.getByName(host) }
            }
            destinations.forEach { destination ->
                runCatching {
                    socket.send(DatagramPacket(bytes, bytes.size, destination, DISCOVERY_PORT))
                }
            }
        }
    }

    private fun finishWorkerAndRestart() {
        if (worker === Thread.currentThread()) worker = null
        running.set(false)
        if (pendingRestart) {
            pendingRestart = false
            start()
        }
    }

    private fun beaconPayload(
        instanceId: String,
        hostAddress: String,
        transport: String?,
        hotspot: Boolean,
    ): String {
        val json = JSONObject()
            .put("type", TYPE)
            .put("version", 1)
            .put("name", "${Build.MANUFACTURER} ${Build.MODEL}".trim())
            .put("instanceId", instanceId)
            .put("portId", portIdProvider())
            .put("host", hostAddress)
            .put("listenerPort", port)
            .put("latencyMs", config.latencyMs)
            .put("bitrateMbps", config.bitrateMbps)
            .put("codec", config.codecPreference.advertisedMimeType())
            .put("width", config.width)
            .put("height", config.height)
            .put("fps", config.fps)
            .put("dynamicRange", config.dynamicRange)
            .put("requiresUsb", config.requiresUsb)
            .put("controlPort", CameraControlServer.CONTROL_PORT)
            .put("busy", busyProvider())
            .put("reservedBy", reservedByProvider().orEmpty())
        if (transport != null) {
            json.put("transport", transport)
        }
        // Extra detail for labels. Older OBS plugins ignore it and see Wi-Fi.
        if (hotspot) json.put("link", UsbNetworkSupport.LINK_HOTSPOT)
        return "$PREFIX $json"
    }

    private fun localWifiAddress(): String? {
        val wifi = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        val ip = wifi.connectionInfo?.ipAddress ?: return null
        if (ip == 0) return null
        // WifiInfo reports little-endian; Formatter applies the same LSB-first order.
        return Formatter.formatIpAddress(ip)
    }

    companion object {
        private const val TAG = "OpenStreamPhoneAdvertiser"
        private const val INSTANCE_PREFERENCES = "shin_phone_discovery"
        private const val INSTANCE_ID_KEY = "phone_instance_id"
        const val DISCOVERY_PORT = 51615
        const val DISCOVERY_MULTICAST_ADDRESS = "239.255.43.99"
        const val PREFIX = "SHIN_PHONE/1"
        const val TYPE = "dev.shin.phone"
        private const val STOP_TIMEOUT_MS = 1_000L
        private const val CONTROL_READY_POLL_MS = 100L
        private const val INITIAL_BURST_COUNT = 5
        private const val INITIAL_BURST_INTERVAL_MS = 200L
        private const val STEADY_BEACON_INTERVAL_MS = 1_000L
        private const val GOODBYE_COUNT = 3
        private const val GOODBYE_INTERVAL_MS = 100L

        /** Has no ports, so plugins that don't know this message ignore it. */
        internal fun closedPayload(instanceId: String, goodbye: Goodbye): String =
            "$PREFIX " + JSONObject().put("type", TYPE).put("version", 1)
                .put("instanceId", instanceId).put("closed", true)
                .put("portId", goodbye.portId).put("proof", goodbye.proof)
    }
}
