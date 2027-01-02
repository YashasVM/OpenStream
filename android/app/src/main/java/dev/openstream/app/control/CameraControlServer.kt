package dev.openstream.app.control

import android.os.SystemClock
import android.util.Log
import dev.openstream.app.camera.Camera2Controller
import dev.openstream.app.camera.OrientationLock
import dev.openstream.app.camera.CameraLens
import dev.openstream.app.stream.SafetyStatus
import dev.openstream.app.stream.StreamConfig
import org.json.JSONException
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

enum class Tally { OFF, PREVIEW, PROGRAM }

internal fun torchCommandAllowed(enabled: Boolean, torchAvailable: Boolean): Boolean =
    !enabled || torchAvailable

internal fun strictLong(json: JSONObject, key: String): Long = when (val value = json.get(key)) {
    is Int -> value.toLong()
    is Long -> value
    else -> throw IllegalArgumentException("integer required")
}

internal fun strictInt(json: JSONObject, key: String): Int {
    val value = strictLong(json, key)
    require(value in Int.MIN_VALUE..Int.MAX_VALUE)
    return value.toInt()
}

internal fun strictFloat(json: JSONObject, key: String): Float {
    val value = json.get(key)
    require(value is Number)
    return value.toFloat().also { require(it.isFinite()) }
}

internal fun parseOrientationLock(json: JSONObject): OrientationLock =
    OrientationLock.entries.firstOrNull { it.wire == json.opt("orientationLock") }
        ?: throw IllegalArgumentException("Invalid orientation lock")

internal fun strictBoolean(json: JSONObject, key: String): Boolean =
    (json.get(key) as? Boolean) ?: throw IllegalArgumentException("boolean required")


data class MicOnlySwitchResult(
    val applied: Boolean,
    val micOnly: Boolean,
    val error: String? = null,
    val requiresForeground: Boolean = false,
)

/**
 * Lightweight HTTP control server that accepts camera control commands from OBS.
 * Runs on port 9101 by default. Provides endpoints:
 *
 * - POST /tally      {"state":"program","reservationToken":"..."}
 * - POST /zoom       {"value": 2.5}
 * - POST /torch      {"enabled": true}
 * - POST /lens       {"lens": "Back"}
 * - POST /camera     {"command":"exposure","value":2} (supported controls in /status)
 * - POST /mic-only   {"enabled": true}
 * - POST /bitrate-limit {"limitKbps": 6000} (this phone's share of the Wi-Fi budget, 0 for none)
 * - POST /reserve    {"sourceInstanceId": "...", "bitrateMbps": 12}
 * - POST /release    {"sourceInstanceId": "..."}
 * - POST /identify   {"label": "CAM B", "subtitle": "Close-up"}
 * - GET  /status     Returns current camera state
 */
class CameraControlServer(
    private val port: Int = CONTROL_PORT,
    private val cameraProvider: () -> Camera2Controller,
    private val lensListProvider: () -> List<CameraLens>,
    private val currentLensProvider: () -> CameraLens,
    private val onSwitchLens: (CameraLens) -> Unit,
    private val onToggleTorch: (Boolean) -> Unit,
    private val reservationProvider: () -> String?,
    private val onReserve: (String, String, Int?) -> Boolean,
    private val onNegotiate: (JSONObject?, String, String, Int?) -> Boolean = { _, _, _, _ -> true },
    private val onNegotiateTransport: ((JSONObject?, String, String, Int?, String) -> Boolean)? = null,
    private val helloProvider: () -> JSONObject? = { null },
    private val onRequestKeyframe: () -> Boolean = { false },
    private val onSyncPulse: (Int) -> Long? = { null },
    private val onReservationCommitted: () -> Unit = {},
    private val sessionProvider: () -> JSONObject = { JSONObject() },
    private val safetyProvider: () -> SafetyStatus? = { null },
    private val linkProvider: () -> JSONObject? = { null },
    private val onRelease: (String) -> Boolean,
    private val onTallyChanged: () -> Unit = {},
    private val onIdentify: (String, String) -> Unit,
    private val micOnlyProvider: () -> Boolean = { false },
    private val onSetMicOnly: (Boolean) -> MicOnlySwitchResult = {
        MicOnlySwitchResult(applied = true, micOnly = it)
    },
    private val srtTiming: () -> Pair<Double, Double>? = { null },
    private val onError: ((String) -> Unit)? = null,
    /** Nothing is answered while the person has this phone disconnected. */
    private val openProvider: () -> Boolean = { true },
) {
    @Volatile var tally = Tally.OFF
        private set

    /** Set by OBS so several phones can share one Wi-Fi network. */
    @Volatile var bitrateLimitBps: Int? = null
        private set

    internal fun clearBitrateLimit() {
        bitrateLimitBps = null
    }

    internal fun resetTally() {
        if (tally == Tally.OFF) return
        tally = Tally.OFF
        onTallyChanged()
    }

    private val running = AtomicBoolean(false)
    private val pendingRestart = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val clientLock = Any()
    private var desiredRunning = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var activeClient: Socket? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var activeReservationToken: String? = null
    @Volatile private var previousReservationToken: String? = null
    @Volatile private var previousControllerAddress: String? = null
    @Volatile private var lastRebindControllerAddress: String? = null
    @Volatile private var activeControllerAddress: String? = null
    @Volatile private var activeReservationSlotLabel: String? = null
    @Volatile private var activeReservationBitrateMbps: Int? = null
    @Volatile private var activeReservationTransport: String = ""
    @Volatile private var activeRequestToken: String? = null

    val currentReservationToken: String?
        get() = activeReservationToken

    val currentReservationTransport: String
        get() = activeReservationTransport

    val isListening: Boolean
        get() = running.get() && serverSocket?.isClosed == false

    private fun bindControlSocket(): ServerSocket? {
        var reported = false
        while (running.get()) {
            try {
                return ServerSocket(port)
            } catch (error: java.net.BindException) {
                if (!reported) {
                    reported = true
                    Log.w(TAG, "Control port $port unavailable; retrying", error)
                    onError?.invoke("Control port $port unavailable. Close any other OpenStream build using it.")
                }
                Thread.sleep(1_000)
            }
        }
        return null
    }

    fun start() {
        synchronized(lifecycleLock) {
            desiredRunning = true
            startLocked()
        }
    }

    private fun startLocked() {
        if (!desiredRunning || !openProvider() || running.get()) return
        if (worker?.isAlive == true) {
            pendingRestart.set(true)
            Log.w(TAG, "Control server worker is still stopping; restart queued")
            return
        }
        if (!running.compareAndSet(false, true)) return
        pendingRestart.set(false)
        worker = Thread(::run, "OpenStreamControlServer").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val thread = synchronized(lifecycleLock) {
            desiredRunning = false
            pendingRestart.set(false)
            running.set(false)
            runCatching { serverSocket?.close() }
            synchronized(clientLock) { runCatching { activeClient?.close() } }
            worker.also { it?.interrupt() }
        }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(STOP_TIMEOUT_MS) }
                .onFailure { Thread.currentThread().interrupt() }
        }
        synchronized(lifecycleLock) {
            if (worker === thread && thread?.isAlive != true) worker = null
            serverSocket = null
            synchronized(clientLock) { activeClient = null }
        }
    }

    private fun run() {
        var openedSocket: ServerSocket? = null
        try {
            val socket = bindControlSocket() ?: return
            openedSocket = socket
            socket.soTimeout = 1000
            synchronized(lifecycleLock) {
                if (!running.get()) return
                serverSocket = socket
            }
            Log.i(TAG, "Camera control server listening on port $port")

            while (running.get()) {
                val client = try {
                    socket.accept()
                } catch (e: java.net.SocketTimeoutException) {
                    continue
                } catch (e: java.net.SocketException) {
                    if (running.get()) Log.w(TAG, "Socket error", e)
                    break
                }
                synchronized(clientLock) { activeClient = client }
                try {
                    handleClient(client)
                } finally {
                    synchronized(clientLock) {
                        if (activeClient === client) activeClient = null
                    }
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            if (running.get()) {
                Log.e(TAG, "Control server error", e)
                onError?.invoke("Control server error: ${e.message ?: "unknown"}")
            }
        } finally {
            runCatching { openedSocket?.close() }
            synchronized(lifecycleLock) {
                if (serverSocket === openedSocket) serverSocket = null
                running.set(false)
                if (worker === Thread.currentThread()) {
                    worker = null
                }
                val restart = pendingRestart.getAndSet(false)
                if (restart && desiredRunning) {
                    startLocked()
                }
            }
        }
    }

    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = 5000
            runCatching { client.tcpNoDelay = true }
            val input = BufferedInputStream(client.getInputStream())
            val writer = PrintWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8), false)
            val controllerAddress = client.inetAddress?.hostAddress.orEmpty()
            val localAddress = client.localAddress?.hostAddress.orEmpty()

            // Parse request line
            val requestLine = readAsciiLine(input, MAX_REQUEST_LINE_BYTES) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) {
                sendResponse(writer, 400, """{"error":"bad request"}""")
                return
            }
            val method = parts[0]
            val path = parts[1]

            // Read headers to get Content-Length and validate native JSON requests.
            var contentLength = 0
            var contentType: String? = null
            var requestToken: String? = null
            var headerBytes = 0
            var line = readAsciiLine(input, MAX_HEADER_LINE_BYTES)
            while (line != null && line.isNotEmpty()) {
                headerBytes += line.toByteArray(Charsets.US_ASCII).size + 2
                if (headerBytes > MAX_HEADER_BYTES) {
                    sendResponse(writer, 413, """{"error":"headers too large"}""")
                    return
                }
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: -1
                }
                if (line.startsWith("Content-Type:", ignoreCase = true)) {
                    contentType = line.substringAfter(":").trim()
                }
                if (line.startsWith("X-OpenStream-Token:", ignoreCase = true)) {
                    requestToken = line.substringAfter(":").trim().takeIf { it.isNotEmpty() }
                }
                line = readAsciiLine(input, MAX_HEADER_LINE_BYTES)
            }
            if (line == null || contentLength !in 0..MAX_BODY_BYTES) {
                sendResponse(writer, if (contentLength > MAX_BODY_BYTES) 413 else 400,
                    if (contentLength > MAX_BODY_BYTES) """{"error":"request too large"}"""
                    else """{"error":"bad request"}""")
                return
            }

            val requiresJson = method == "POST" && when (path) {
                "/tally", "/zoom", "/torch", "/lens", "/reserve", "/release", "/identify", "/camera", "/mic-only", "/keyframe", "/clock-sync", "/sync-pulse", "/bitrate-limit" -> true
                else -> false
            }
            val mediaType = contentType?.substringBefore(';')?.trim()
            if (requiresJson && !mediaType.equals("application/json", ignoreCase = true)) {
                sendResponse(writer, 415, """{"error":"application/json required"}""")
                return
            }

            // Read body if present
            val body = if (contentLength > 0) {
                val bytes = ByteArray(contentLength)
                var offset = 0
                while (offset < bytes.size) {
                    val read = input.read(bytes, offset, bytes.size - offset)
                    if (read < 0) {
                        sendResponse(writer, 400, """{"error":"incomplete request"}""")
                        return
                    }
                    offset += read
                }
                String(bytes, Charsets.UTF_8)
            } else ""

            if (!openProvider()) return

            // This is a native LAN control protocol, not a browser API. Do not
            // expose permissive CORS/preflight behavior: a web page running on
            // the reserving OBS host would otherwise share the same peer IP and
            // could satisfy the peer-authorization boundary. Requiring JSON for
            // every mutating route also forces browsers through preflight, which
            // this server intentionally does not support.
            // Handlers return (HTTP status, JSON body) so peer/token failures
            // surface as 401/403/409 instead of always 200. Error bodies use
            // the envelope {"ok":false,"error":...} plus the legacy
            // unauthorized/busy/stale flags for compatibility.
            activeRequestToken = requestToken
            val (statusCode, response) = try {
                when {
                    method == "GET" && path == "/hello" ->
                        handleHello(controllerAddress, localAddress)
                    method == "GET" && path == "/status" ->
                        if (isAuthorizedController(controllerAddress)) 200 to handleStatus()
                        else 401 to unauthorizedControlResponse()
                    method == "POST" && path == "/tally" -> handleTally(body, controllerAddress)
                    method == "POST" && path == "/bitrate-limit" -> handleBitrateLimit(body, controllerAddress)
                    method == "POST" && path == "/camera" -> handleCamera(body, controllerAddress)
                    method == "POST" && path == "/zoom" -> handleZoom(body, controllerAddress)
                    method == "POST" && path == "/torch" -> handleTorch(body, controllerAddress)
                    method == "POST" && path == "/lens" -> handleLens(body, controllerAddress)
                    method == "POST" && path == "/mic-only" -> handleMicOnly(body, controllerAddress)
                    method == "POST" && path == "/reserve" -> handleReserve(body, controllerAddress, localAddress)
                    method == "POST" && path == "/release" -> handleRelease(body, controllerAddress)
                    method == "POST" && path == "/identify" -> handleIdentify(body, controllerAddress)
                    method == "POST" && path == "/keyframe" -> handleKeyframe(body, controllerAddress)
                    method == "POST" && path == "/clock-sync" -> handleClockSync(body, controllerAddress)
                    method == "POST" && path == "/sync-pulse" -> handleSyncPulse(body, controllerAddress)
                    else -> {
                        sendResponse(writer, 404, """{"ok":false,"error":"not found"}""")
                        return
                    }
                }
            } finally {
                activeRequestToken = null
            }
            sendResponse(writer, statusCode, response)
        } catch (e: Exception) {
            Log.w(TAG, "Error handling control request", e)
        } finally {
            runCatching { client.close() }
        }
    }

    private fun sendResponse(writer: PrintWriter, code: Int, body: String) {
        val status = when (code) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            409 -> "Conflict"
            413 -> "Payload Too Large"
            415 -> "Unsupported Media Type"
            else -> "Error"
        }
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        writer.print("HTTP/1.1 $code $status\r\n")
        writer.print("Content-Type: application/json\r\n")
        writer.print("Content-Length: ${bodyBytes.size}\r\n")
        writer.print("Connection: close\r\n")
        writer.print("\r\n")
        writer.print(body)
        writer.flush()
    }

    /** Reads a CRLF-delimited HTTP line without decoding body bytes as characters. */
    private fun readAsciiLine(input: BufferedInputStream, maxBytes: Int): String? {
        val bytes = ArrayList<Byte>(minOf(maxBytes, 256))
        while (bytes.size <= maxBytes) {
            val value = input.read()
            if (value < 0) return null
            if (value == '\n'.code) {
                if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.removeAt(bytes.lastIndex)
                return bytes.toByteArray().toString(Charsets.US_ASCII)
            }
            bytes.add(value.toByte())
        }
        return null
    }

    private fun handleStatus(): String {
        val camera = cameraProvider()
        val json = JSONObject()
            .put("zoom", camera.zoomRatio.toDouble())
            .put("zoomMin", camera.zoomRange.start.toDouble())
            .put("zoomMax", camera.zoomRange.endInclusive.toDouble())
            .put("currentLens", currentLensProvider().shortLabel)
            .put("availableLenses", JSONArray(lensListProvider().map { it.shortLabel }))
            .put("torchAvailable", camera.isTorchAvailable)
            .put("torchEnabled", camera.isTorchEnabled)
            .put("micOnly", micOnlyProvider())
            .put("reservedBy", reservationProvider().orEmpty())
            .put("cameraControls", cameraControlsJson(camera))
            .put("bitrateLimitKbps", (bitrateLimitBps ?: 0) / 1000)
        linkProvider()?.let { json.put("link", it) }
        safetyProvider()?.let { safety ->
            json.put("thermalStatus", safety.thermalStatus)
                .put("thermalHeadroom", safety.thermalHeadroom?.toDouble())
                .put("thermalTier", safety.tier.name.lowercase())
                .put("batteryTemperatureC", safety.batteryTemperatureC)
                .put("batteryPercent", safety.batteryPercent)
                .put("charging", safety.charging)
                .put("safetyEnabled", safety.enabled)
                .put("autoDimmed", safety.autoDimmed)
                .put("bitrateCapBps", safety.bitrateCapBps)
                .put("capRejected", safety.capRejected)
                .put("safetyWarning", safety.warning)
        }
        return json.toString()
    }

    private fun cameraControlsJson(camera: Camera2Controller): JSONObject {
        val caps = camera.controlCapabilities
        val state = camera.controlState
        val frame = camera.frameSettings
        return JSONObject()
            .put("frameTransformSupported", camera.supportsFrameTransform)
            .put("orientationLock", frame.orientation.wire).put("mirror", frame.mirror)
            .put("exposureMin", caps.exposureMin).put("exposureMax", caps.exposureMax)
            .put("exposureStep", caps.exposureStep.toDouble())
            .put("aeLock", caps.aeLock).put("awbLock", caps.awbLock)
            .put("focusLock", caps.focusLock).put("tapFocus", caps.tapFocus)
            .put("exposureTimeMinNs", caps.exposureTimeMinNs).put("exposureTimeMaxNs", caps.exposureTimeMaxNs)
            .put("isoMin", caps.isoMin).put("isoMax", caps.isoMax)
            .put("focusMaxDiopters", caps.focusMaxDiopters.toDouble())
            .put("stabilizationModes", JSONArray(caps.stabilizationModes))
            .put("stabilizationMode", state.stabilizationMode)
            .put("whiteBalanceModes", JSONArray(caps.whiteBalanceModes))
            .put("exposureCompensation", state.exposureCompensation)
            .put("aeLocked", state.aeLocked).put("awbLocked", state.awbLocked)
            .put("focusLocked", state.focusLocked)
            .put("exposureTimeNs", state.exposureTimeNs ?: JSONObject.NULL)
            .put("sensitivityIso", state.sensitivityIso ?: JSONObject.NULL)
            .put("focusDiopters", state.focusDiopters?.toDouble() ?: JSONObject.NULL)
            .put("whiteBalanceMode", state.whiteBalanceMode)
    }

    private fun handleHello(controllerAddress: String, localAddress: String): Pair<Int, String> {
        if (!isLoopbackAddress(controllerAddress) || !isLoopbackAddress(localAddress)) {
            return 403 to """{"ok":false,"error":"loopback only"}"""
        }
        val payload = helloProvider() ?: return 404 to """{"ok":false,"error":"unavailable"}"""
        return 200 to payload.toString()
    }

    private fun handleCamera(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return 401 to unauthorizedControlResponse()
        val json = parseJson(body) ?: return malformedResponse("camera")
        val camera = cameraProvider()
        val accepted = try {
            when (json.getString("command")) {
                "orientationLock" -> camera.setFrameSettings(orientation = parseOrientationLock(json))
                "mirror" -> camera.setFrameSettings(mirror = strictBoolean(json, "mirror"))
                "exposure" -> camera.setExposureCompensation(strictInt(json, "value"))
                "aeLock" -> camera.setAeLock(strictBoolean(json, "enabled"))
                "awbLock" -> camera.setAwbLock(strictBoolean(json, "enabled"))
                "focusLock" -> camera.setFocusLock(strictBoolean(json, "enabled"))
                "focus" -> camera.focusAt(strictFloat(json, "x"), strictFloat(json, "y"))
                "manualExposure" -> camera.setManualExposure(
                    if (json.isNull("exposureTimeNs")) null else strictLong(json, "exposureTimeNs"),
                    if (json.isNull("sensitivityIso")) null else strictInt(json, "sensitivityIso"),
                )
                "manualFocus" -> camera.setManualFocus(if (json.isNull("diopters")) null else strictFloat(json, "diopters"))
                "stabilization" -> camera.setStabilization(json.opt("mode") as? String ?: return malformedResponse("camera"))
                "whiteBalance" -> camera.setWhiteBalance(strictInt(json, "mode"))
                "reset" -> { camera.resetControls(); true }
                else -> return malformedResponse("camera")
            }
        } catch (_: IllegalArgumentException) {
            return malformedResponse("camera")
        } catch (_: JSONException) {
            return malformedResponse("camera")
        }
        return (if (accepted) 200 else 409) to JSONObject().put("ok", accepted)
            .put("cameraControls", cameraControlsJson(camera))
            .apply { if (!accepted) put("error", "unsupported control or value outside current lens range") }
            .toString()
    }

    private fun handleMicOnly(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return 401 to unauthorizedControlResponse()
        val json = parseJson(body) ?: return malformedResponse("mic-only")
        val enabled = try {
            strictBoolean(json, "enabled")
        } catch (_: Exception) {
            return malformedResponse("mic-only")
        }
        val result = try {
            onSetMicOnly(enabled)
        } catch (error: Throwable) {
            Log.e(TAG, "Mic-Only switch failed", error)
            MicOnlySwitchResult(
                applied = false,
                micOnly = micOnlyProvider(),
                error = error.message ?: "Failed to switch stream profile",
            )
        }
        val statusCode = if (result.applied) 200 else 409
        return statusCode to JSONObject()
            .put("ok", result.applied)
            .put("applied", result.applied)
            .put("micOnly", result.micOnly)
            .apply {
                if (result.requiresForeground) put("requiresForeground", true)
                result.error?.let { put("error", it) }
            }
            .toString()
    }

    internal fun handleMicOnlyRequest(
        body: String,
        controllerAddress: String,
    ): Pair<Int, String> = handleMicOnly(body, controllerAddress)

    private fun isAuthorizedController(controllerAddress: String): Boolean {
        val peerOk = reservationProvider() != null &&
            controllerAddress.isNotEmpty() &&
            controllerAddress == activeControllerAddress
        if (!peerOk) return false
        // On loopback (ADB forward), other apps on the same phone share 127.0.0.1.
        // Require the active reservation secret in constant time for every request.
        if (isLoopbackAddress(controllerAddress)) {
            val expected = activeReservationToken ?: return false
            val provided = activeRequestToken ?: return false
            return MessageDigest.isEqual(
                expected.toByteArray(Charsets.UTF_8),
                provided.toByteArray(Charsets.UTF_8),
            )
        }
        return true
    }

    internal fun isPeerAuthorized(
        controllerAddress: String,
        requestToken: String? = null,
    ): Boolean {
        val previous = activeRequestToken
        activeRequestToken = requestToken
        return try {
            isAuthorizedController(controllerAddress)
        } finally {
            activeRequestToken = previous
        }
    }

    internal fun handleReserveRequest(
        body: String,
        controllerAddress: String,
        localAddress: String = "",
    ): Pair<Int, String> = handleReserve(body, controllerAddress, localAddress)

    /** Proves to the OBS source holding this phone that a goodbye for [portId] is genuine. */
    internal fun goodbyeProof(portId: String): String? =
        activeReservationToken?.let { computeGoodbyeProof(it, portId) }

    private fun hasValidRebindProof(
        activeToken: String?,
        localAddress: String,
        nextToken: String?,
        providedProof: String?,
    ): Boolean {
        if (activeToken == null || activeToken.length < MIN_REBIND_TOKEN_CHARS ||
            nextToken == null || nextToken.length < MIN_REBIND_TOKEN_CHARS ||
            nextToken == activeToken ||
            localAddress.isEmpty() || providedProof.isNullOrEmpty()
        ) {
            return false
        }
        val expected = computeRebindProof(activeToken, localAddress, nextToken)
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            providedProof.lowercase().toByteArray(Charsets.UTF_8),
        )
    }

    private fun unauthorizedControlResponse(): String =
        """{"ok":false,"unauthorized":true,"error":"unauthorized"}"""

    private fun busyReservationResponse(currentReservation: String): String = JSONObject()
        .put("ok", false)
        .put("busy", true)
        .put("reservedBy", currentReservation)
        .put("error", "busy")
        .toString()

    /** Parses a control-request body; null means malformed JSON (caller replies 400). */
    private fun parseJson(body: String): JSONObject? {
        return try {
            JSONObject(body)
        } catch (_: JSONException) {
            null
        }
    }

    private fun malformedResponse(name: String): Pair<Int, String> =
        400 to """{"ok":false,"error":"malformed $name request"}"""

    internal fun handleTally(body: String, controllerAddress: String): Pair<Int, String> {
        val json = parseJson(body) ?: return malformedResponse("tally")
        if (activeRequestToken == null && isLoopbackAddress(controllerAddress)) {
            activeRequestToken = json.opt("reservationToken") as? String
        }
        if (!isAuthorizedController(controllerAddress)) return 401 to unauthorizedControlResponse()
        val token = activeReservationToken ?: return 401 to unauthorizedControlResponse()
        if (json.opt("reservationToken") != token) return 401 to unauthorizedControlResponse()
        tally = when (json.opt("state")) {
            "off" -> Tally.OFF
            "preview" -> Tally.PREVIEW
            "program" -> Tally.PROGRAM
            else -> return malformedResponse("tally")
        }
        onTallyChanged()
        return 200 to """{"ok":true}"""
    }

    internal fun handleBitrateLimit(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return 401 to unauthorizedControlResponse()
        val kbps = parseJson(body)?.let { json -> runCatching { strictInt(json, "limitKbps") }.getOrNull() }
            ?.takeIf { it in 0..100_000 } ?: return malformedResponse("bitrate-limit")
        bitrateLimitBps = if (kbps == 0) null else maxOf(kbps, 250) * 1000
        return 200 to """{"ok":true}"""
    }

    private fun handleZoom(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        // Malformed JSON must return 400 with an error envelope, never hang
        // or close the connection without a response (bounded queue rule:
        // every request gets exactly one bounded response).
        val value = parseJson(body)?.let { json ->
            runCatching { json.getDouble("value").toFloat() }.getOrNull()
        } ?: return malformedResponse("zoom")
        val applied = cameraProvider().setZoom(value)
        return 200 to """{"ok":true,"zoom":$applied}"""
    }

    private fun handleTorch(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        val enabled = parseJson(body)?.let { json ->
            runCatching { json.getBoolean("enabled") }.getOrNull()
        } ?: return malformedResponse("torch")
        onToggleTorch(enabled)
        return 200 to """{"ok":true,"torch":$enabled}"""
    }

    private fun handleLens(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        val lensLabel = parseJson(body)?.let { json ->
            runCatching { json.getString("lens") }.getOrNull()
        } ?: return malformedResponse("lens")
        val available = lensListProvider()
        val target = available.firstOrNull { it.shortLabel == lensLabel }
            ?: return 404 to """{"ok":false,"error":"lens not found","available":${available.map { "\"${it.shortLabel}\"" }}}"""
        onSwitchLens(target)
        return 200 to """{"ok":true,"lens":"${target.shortLabel}"}"""
    }

    private fun handleReserve(
        body: String,
        controllerAddress: String,
        localAddress: String = "",
    ): Pair<Int, String> {
        if (!openProvider()) return 403 to """{"ok":false,"error":"disconnected"}"""
        val json = parseJson(body) ?: return malformedResponse("reserve")
        val sourceInstanceId = json.optString("sourceInstanceId").trim()
        if (sourceInstanceId.isEmpty()) return 400 to """{"ok":false,"error":"missing sourceInstanceId"}"""
        val reservationToken = json.optString("reservationToken").trim().ifEmpty { null }
        if (reservationToken != null && reservationToken.length > MAX_RESERVATION_TOKEN_CHARS) {
            return 400 to """{"ok":false,"error":"reservation token too large"}"""
        }
        val rebindProof = json.optString("rebindProof").trim().ifEmpty { null }
        val currentReservation = reservationProvider()
        if (currentReservation != null && currentReservation != sourceInstanceId) {
            return busyReservationResponse(currentReservation).let { 403 to it }
        }
        val currentControllerAddress = activeControllerAddress
        // UI-made (local-only) reservations leave currentControllerAddress == null
        // until the first network reserve binds the peer. Allow the legitimate
        // OBS host claiming the same sourceInstanceId to adopt/bind here instead
        // of failing closed and leaving the reservation sticky. Also allow the
        // same OBS host to rebind from a new address (e.g. USB unplug -> Wi-Fi
        // reconnect) after proving ownership with a SHA-256 proof bound to this
        // socket's local IP and a fresh rotated token so a spoofed LAN peer can
        // never steal or replay the active reservation token.
        val isUnboundLocalReservation = currentControllerAddress == null
        val matchedActiveRebind = controllerAddress.isNotEmpty() &&
            hasValidRebindProof(activeReservationToken, localAddress, reservationToken, rebindProof)
        val isKnownRebindRetryPeer = controllerAddress.isNotEmpty() &&
            (controllerAddress == lastRebindControllerAddress ||
                controllerAddress == previousControllerAddress)
        val matchedRetryRebind = !matchedActiveRebind &&
            isKnownRebindRetryPeer &&
            hasValidRebindProof(previousReservationToken, localAddress, reservationToken, rebindProof)
        val provedReservationOwnership = matchedActiveRebind || matchedRetryRebind
        if (currentReservation == sourceInstanceId &&
            !isUnboundLocalReservation &&
            !provedReservationOwnership &&
            (controllerAddress.isEmpty() ||
                controllerAddress != currentControllerAddress)
        ) {
            return unauthorizedControlResponse().let { 401 to it }
        }
        val rebindAck = when {
            matchedActiveRebind -> computeRebindAck(
                activeReservationToken!!,
                localAddress,
                reservationToken!!,
            )
            matchedRetryRebind -> computeRebindAck(
                previousReservationToken!!,
                localAddress,
                reservationToken!!,
            )
            else -> null
        }
        val slotLabel = json.optString("slotLabel", "")
        val bitrateMbps = if (json.has("bitrateMbps")) {
            // Strict validation: only plain integers are accepted. The previous
            // optInt() path coerced booleans, strings, and doubles to 0 and then
            // to 8 Mbps silently; non-integers are now a 400.
            val rawBitrate = json.opt("bitrateMbps")
            val intBitrate = when (rawBitrate) {
                is Int -> rawBitrate
                is Long -> if (rawBitrate in Int.MIN_VALUE..Int.MAX_VALUE) rawBitrate.toInt() else null
                else -> null
            } ?: return 400 to """{"ok":false,"error":"invalid bitrateMbps"}"""
            intBitrate.coerceIn(
                StreamConfig.MIN_BITRATE_MBPS,
                StreamConfig.MAX_BITRATE_MBPS,
            )
        } else null
        val requestedTransport = json.optString("transport", "").trim()
        if (isLoopbackAddress(controllerAddress) &&
            (reservationToken == null || reservationToken.length < MIN_REBIND_TOKEN_CHARS)
        ) {
            return 400 to """{"ok":false,"error":"loopback reservation requires a reservationToken"}"""
        }
        val negotiated = if (onNegotiateTransport != null) {
            onNegotiateTransport.invoke(
                json.optJSONObject("receiverCapabilities"),
                controllerAddress,
                localAddress,
                bitrateMbps,
                requestedTransport,
            )
        } else {
            onNegotiate(json.optJSONObject("receiverCapabilities"), controllerAddress, localAddress, bitrateMbps)
        }
        if (!negotiated) {
            return 409 to JSONObject().put("ok", false).put("error", "Selected mode requires compatible receiver, camera and verified USB peer").toString()
        }
        val sameReservationConfig = currentReservation == sourceInstanceId &&
            activeReservationSlotLabel == slotLabel &&
            activeReservationBitrateMbps == bitrateMbps &&
            activeReservationTransport == requestedTransport
        if (sameReservationConfig) {
            if (matchedActiveRebind) {
                previousReservationToken = activeReservationToken
                previousControllerAddress = currentControllerAddress
                lastRebindControllerAddress = controllerAddress
            } else if (!matchedRetryRebind) {
                previousReservationToken = null
                previousControllerAddress = null
                lastRebindControllerAddress = null
            }
            activeReservationToken = reservationToken
            activeControllerAddress = controllerAddress.ifEmpty { null }
            activeReservationTransport = requestedTransport
            onReservationCommitted()
            return 200 to JSONObject()
                .put("ok", true)
                .put("reservedBy", sourceInstanceId)
                .apply { if (rebindAck != null) put("rebindAck", rebindAck) }
                .put("session", sessionProvider())
                .toString()
        }
        val accepted = onReserve(sourceInstanceId, slotLabel, bitrateMbps)
        return if (accepted) {
            if (matchedActiveRebind) {
                previousReservationToken = activeReservationToken
                previousControllerAddress = currentControllerAddress
                lastRebindControllerAddress = controllerAddress
            } else if (!matchedRetryRebind) {
                previousReservationToken = null
                previousControllerAddress = null
                lastRebindControllerAddress = null
            }
            activeReservationToken = reservationToken
            activeControllerAddress = controllerAddress.ifEmpty { null }
            activeReservationSlotLabel = slotLabel
            activeReservationBitrateMbps = bitrateMbps
            activeReservationTransport = requestedTransport
            onReservationCommitted()
            200 to JSONObject()
                .put("ok", true)
                .put("reservedBy", sourceInstanceId)
                .apply { if (rebindAck != null) put("rebindAck", rebindAck) }
                .put("session", sessionProvider())
                .toString()
        } else {
            busyReservationResponse(reservationProvider().orEmpty()).let { 403 to it }
        }
    }

    private fun handleRelease(body: String, controllerAddress: String): Pair<Int, String> {
        val json = parseJson(body) ?: return malformedResponse("release")
        val sourceInstanceId = json.optString("sourceInstanceId").trim()
        if (sourceInstanceId.isEmpty()) return 400 to """{"ok":false,"error":"missing sourceInstanceId"}"""
        val reservationToken = json.optString("reservationToken").trim().ifEmpty { activeRequestToken }
        val currentReservation = reservationProvider()
        // Same local-only adoption rule as reserve: an unbound reservation
        // (activeControllerAddress == null, made from the phone UI) may be
        // released by the matching sourceInstanceId so it cannot stick forever.
        // Bound reservations still require the matching controller peer first.
        val unboundLocalRelease = activeControllerAddress == null
        if (currentReservation == sourceInstanceId &&
            !unboundLocalRelease &&
            (controllerAddress.isEmpty() ||
                controllerAddress != activeControllerAddress)
        ) {
            return unauthorizedControlResponse().let { 401 to it }
        }
        if (currentReservation == sourceInstanceId &&
            activeReservationToken != null &&
            reservationToken != activeReservationToken
        ) {
            return 409 to """{"ok":false,"stale":true,"error":"stale reservation token"}"""
        }
        val released = onRelease(sourceInstanceId)
        if (released && reservationProvider() != sourceInstanceId) {
            resetTally()
            clearBitrateLimit()
            activeReservationToken = null
            activeControllerAddress = null
            activeReservationSlotLabel = null
            activeReservationBitrateMbps = null
            activeReservationTransport = ""
            previousReservationToken = null
            previousControllerAddress = null
            lastRebindControllerAddress = null
        }
        return 200 to """{"ok":$released}"""
    }

    @Volatile private var lastKeyframeRequestNs: Long = 0L

    private fun handleKeyframe(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        if (body.isNotBlank() && parseJson(body) == null) return malformedResponse("keyframe")
        val nowNs = System.nanoTime()
        val lastNs = lastKeyframeRequestNs
        if (lastNs != 0L && nowNs - lastNs < KEYFRAME_REQUEST_COOLDOWN_NS) {
            return 200 to """{"ok":true,"throttled":true}"""
        }
        return if (onRequestKeyframe()) {
            lastKeyframeRequestNs = nowNs
            200 to """{"ok":true}"""
        } else {
            409 to """{"ok":false,"error":"not streaming"}"""
        }
    }

    private fun handleClockSync(body: String, controllerAddress: String): Pair<Int, String> {
        // Capture phone CLOCK_BOOTTIME immediately on arrival so it matches
        // Camera2 / MediaCodec presentationTimeUs directly.
        val t2Us = monotonicBoottimeUs()
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        val json = if (body.isBlank()) JSONObject() else (parseJson(body) ?: return malformedResponse("clock-sync"))
        val t1Us = if (json.has("t1Us")) {
            runCatching { strictLong(json, "t1Us") }.getOrElse { return malformedResponse("clock-sync") }
        } else 0L
        val timing = srtTiming()
        val t3Us = monotonicBoottimeUs()
        return 200 to JSONObject()
            .put("ok", true)
            .put("t1Us", t1Us)
            .put("t2Us", t2Us)
            .put("t3Us", t3Us)
            .put("srtRttMs", timing?.first)
            .put("srtSendBufferMs", timing?.second)
            .toString()
    }

    private fun handleSyncPulse(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        val json = if (body.isBlank()) JSONObject() else (parseJson(body) ?: return malformedResponse("sync-pulse"))
        val durationMs = if (json.has("durationMs")) {
            runCatching { strictInt(json, "durationMs") }.getOrElse { return malformedResponse("sync-pulse") }
                .coerceIn(30, 250)
        } else 80
        val pulseTimeUs = onSyncPulse(durationMs)
            ?: return 409 to """{"ok":false,"error":"sync pulse unavailable"}"""
        return 200 to JSONObject()
            .put("ok", true)
            .put("pulseTimeUs", pulseTimeUs)
            .put("durationMs", durationMs)
            .toString()
    }

    private fun monotonicBoottimeUs(): Long = runCatching {
        SystemClock.elapsedRealtimeNanos() / 1_000L
    }.getOrElse { System.nanoTime() / 1_000L }

    private fun handleIdentify(body: String, controllerAddress: String): Pair<Int, String> {
        if (!isAuthorizedController(controllerAddress)) return unauthorizedControlResponse().let { 401 to it }
        val json = parseJson(body) ?: return malformedResponse("identify")
        val label = json.optString("label", "CAM").ifBlank { "CAM" }
        val subtitle = json.optString("subtitle", "")
        onIdentify(label, subtitle)
        return 200 to """{"ok":true}"""
    }

    companion object {
        private const val TAG = "OpenStreamControl"
        const val CONTROL_PORT = 9101
        private const val MAX_REQUEST_LINE_BYTES = 2_048
        private const val MAX_HEADER_LINE_BYTES = 2_048
        private const val MAX_HEADER_BYTES = 8_192
        private const val MAX_BODY_BYTES = 8_192
        private const val MIN_REBIND_TOKEN_CHARS = 32
        private const val MAX_RESERVATION_TOKEN_CHARS = 256
        private const val STOP_TIMEOUT_MS = 1_000L
        private const val KEYFRAME_REQUEST_COOLDOWN_NS = 250_000_000L

        internal fun isLoopbackAddress(address: String): Boolean {
            val trimmed = address.trim()
            return trimmed == "127.0.0.1" || trimmed == "::1" || trimmed == "0:0:0:0:0:0:0:1"
        }

        internal fun computeRebindProof(
            activeToken: String,
            localAddress: String,
            nextToken: String,
        ): String = sha256Hex("$activeToken|$localAddress|$nextToken")

        internal fun computeRebindAck(
            activeToken: String,
            localAddress: String,
            nextToken: String,
        ): String = sha256Hex("$activeToken|ack|$localAddress|$nextToken")

        internal fun computeGoodbyeProof(activeToken: String, portId: String): String =
            sha256Hex("$activeToken|goodbye|$portId")

        private fun sha256Hex(material: String): String {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(material.toByteArray(Charsets.UTF_8))
            return buildString(digest.size * 2) {
                for (byte in digest) {
                    append("%02x".format(byte.toInt() and 0xff))
                }
            }
        }
    }
}
