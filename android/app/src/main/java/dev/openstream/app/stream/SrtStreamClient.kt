package dev.openstream.app.stream

import dev.openstream.app.encoder.EncodedAccessUnit
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI
import java.util.concurrent.atomic.AtomicLong

data class StreamStats(
    val accessUnitsSent: Long = 0,
    val audioAccessUnitsSent: Long = 0,
    val keyframesSent: Long = 0,
    val bytesSent: Long = 0,
    val sendFailures: Long = 0,
    val lastPresentationTimeUs: Long = 0,
) {
    val secondsSent: Double
        get() = lastPresentationTimeUs / 1_000_000.0
}

data class SrtSendResult(
    val sent: Boolean,
    val sessionGeneration: Long,
    val recoveryRequired: Boolean = false,
    val requestKeyframe: Boolean = false,
)

/** Socket counters, rather than the encoded bytes accepted into the native queue. */
data class SrtPublisherStats(
    val sentBytes: Long = 0,
    val droppedPackets: Long = 0,
    val bufferedPackets: Int = 0,
    val bufferedMs: Int = 0,
    val queuedAccessUnits: Int = 0,
)

/** The message comes from fixed native diagnostics and contains no URL or credentials. */
class SrtPublisherException(message: String) : IllegalStateException(message)

class SrtStreamClient : EncodedMediaSink {
    @Volatile private var connected = false
    @Volatile var requiredLocalAddress: String? = null
        set(value) {
            require(value == null || value.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")))
            field = value
        }

    @Volatile var requiredInterfaceName: String? = null
    @Volatile var requiredPeerAddress: String? = null

    /** Android network for OBS sockets, or 0 for the default one. See LocalNetworks. */
    @Volatile var networkHandle: Long = 0L
    /** Feature #4: Optional hot-standby cellular IPv4 for libsrt 1.5.7 SRT_GTYPE_BACKUP bonding. */
    @Volatile var backupLocalAddress: String? = null
        set(value) {
            require(value == null || value.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")))
            field = value
        }
    @Volatile var backupRemoteHost: String? = null
    @Volatile var bondingMode: String? = null

    private fun isPubliclyRoutableTarget(url: String): Boolean {
        val host = runCatching { URI(url).host }.getOrNull()?.trim('[', ']') ?: return false
        if (host.isBlank() || host == "0.0.0.0" || host == "localhost" || host == "::" || host == "::1") return false
        val addr = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
        return !addr.isAnyLocalAddress && !addr.isLoopbackAddress &&
            !addr.isLinkLocalAddress && !addr.isSiteLocalAddress
    }

    private fun boundUrl(url: String): String {
        var result = requiredLocalAddress?.let {
            url + (if ('?' in url) "&" else "?") + "localaddr=$it" +
                "&localif=${checkNotNull(requiredInterfaceName).also { name -> require(name.matches(Regex("[a-zA-Z0-9_.-]+"))) }}" +
                "&peeraddr=${checkNotNull(requiredPeerAddress).also { peer -> require(peer.matches(Regex("[0-9.]+"))) }}"
        } ?: networkHandle.takeIf { it != 0L }?.let { url + (if ('?' in url) "&" else "?") + "nethandle=$it" }
            ?: url
        val backupIp = backupLocalAddress
        val backupHost = backupRemoteHost
        val mode = bondingMode
        // Only attach cellular multi-path bonding when the destination is reachable
        // over cellular (public IP/hostname or explicit backupHost), never for
        // listener URLs or private LAN RFC1918 targets.
        val hasRoutableBackup = backupHost != null || isPubliclyRoutableTarget(url)
        if (requiredLocalAddress == null && backupIp != null && hasRoutableBackup &&
            (mode == "backup" || mode == "broadcast")
        ) {
            result += (if ('?' in result) "&" else "?") + "bonding=$mode&backupaddr=$backupIp"
            if (backupHost != null) {
                result += "&backuphost=$backupHost"
            }
        }
        return result
    }
    private val sessionGeneration = AtomicLong()
    private val operationLock = Any()
    private val stateLock = Any()

    val isNativeAvailable: Boolean
        get() = SrtNativeBridge.isAvailable
    val nativeLoadError: Throwable?
        get() = SrtNativeBridge.loadError
    val stats: StreamStats
        get() = StreamStats(
            accessUnitsSent = accessUnitsSent.get(),
            audioAccessUnitsSent = audioAccessUnitsSent.get(),
            keyframesSent = keyframesSent.get(),
            bytesSent = bytesSent.get(),
            sendFailures = sendFailures.get(),
            lastPresentationTimeUs = lastPresentationTimeUs.get(),
        )

    private val accessUnitsSent = AtomicLong()
    private val audioAccessUnitsSent = AtomicLong()
    private val keyframesSent = AtomicLong()
    private val bytesSent = AtomicLong()
    private val sendFailures = AtomicLong()
    private val lastPresentationTimeUs = AtomicLong()

    /**
     * Blocking IRL caller connect; run off the UI thread. OBS and IRL share one
     * process-global native session and must never run at the same time.
     */
    fun connectPublisher(
        url: String,
        width: Int,
        height: Int,
        fps: Int,
        shouldConnect: () -> Boolean = { true },
    ) {
        val uri = runCatching { URI(url) }.getOrNull()
        require(uri?.scheme == "srt" && !uri.host.isNullOrBlank() && uri.port in 1..65535 &&
            uri.rawQuery.orEmpty().split('&').contains("irl=1")) { "Invalid IRL SRT publish URL" }
        synchronized(operationLock) {
            if (!shouldConnect()) return
            establishSession("publish") { generation ->
                var didConnect = false
                for (candidate in resolvedConnectUrls(url)) {
                    if (!shouldConnect() || !isCurrentSessionGeneration(generation)) break
                    if (SrtNativeBridge.connect(candidate, "video/avc", width, height, fps, generation)) {
                        didConnect = true
                        break
                    }
                    // The native error slot is process-global; once superseded it
                    // describes the replacement attempt, not this one.
                    if (!isCurrentSessionGeneration(generation)) break
                    val detail = SrtNativeBridge.connectError()
                    if (detail.startsWith("AUTH:") || detail.startsWith("CONFIG:")) {
                        throw SrtPublisherException(detail)
                    }
                }
                if (!didConnect && isCurrentSessionGeneration(generation)) {
                    throw SrtPublisherException(SrtNativeBridge.connectError())
                }
                didConnect
            }
        }
    }

    /** Native socket counters for the current IRL session; zero when disconnected. */
    fun publisherStats(): SrtPublisherStats {
        // Snapshot under lock, query native unlocked (same discipline as sends).
        val generation = synchronized(stateLock) {
            if (!connected) return SrtPublisherStats()
            sessionGeneration.get()
        }
        val values = SrtNativeBridge.stats(generation) ?: return SrtPublisherStats()
        return SrtPublisherStats(values[0], values[1], values[2].toInt(), values[3].toInt(), values[4].toInt())
    }

    fun telemetry(): SrtTelemetry? {
        val generation = synchronized(stateLock) {
            if (!connected) return null
            sessionGeneration.get()
        }
        val values = SrtNativeBridge.telemetry(generation) ?: return null
        if (values.size < 7 || values.any { !it.isFinite() || it < 0 }) return null
        return SrtTelemetry(
            sessionGeneration = generation,
            sentPackets = values[0].toLong(),
            lostPackets = values[1].toLong(),
            retransmittedPackets = values[2].toLong(),
            rttMs = values[3],
            sendBufferMs = values[4],
            queuedBytes = values[5].toLong(),
            sendBufferPackets = values[6].toInt(),
            estimatedBandwidthMbps = if (values.size > 7) values[7] else 0.0,
            sendRateMbps = if (values.size > 8) values[8] else 0.0,
            srtDroppedPackets = if (values.size > 9) values[9].toLong() else 0L,
            queueDroppedFrames = if (values.size > 10) values[10].toLong() else 0L,
            needsKeyframe = values.size > 11 && values[11] >= 0.5,
        ).takeIf { isCurrentSessionGeneration(generation) }
    }

    /** Running totals for OBS, which works out the current bitrate and loss from two of them. */
    fun linkStatus(): JSONObject? {
        val sample = telemetry() ?: return null
        return JSONObject()
            .put("session", sample.sessionGeneration)
            .put("atMs", android.os.SystemClock.elapsedRealtime())
            .put("bytes", stats.bytesSent)
            .put("packets", sample.sentPackets)
            .put("lost", sample.lostPackets)
            .put("rttMs", sample.rttMs)
    }

    fun connect(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        audioOnly: Boolean = false,
    ) {
        require(url.startsWith("srt://")) { "shin V1 expects an SRT URL" }
        synchronized(operationLock) {
            establishSession("connection") { generation ->
                SrtNativeBridge.setAudioOnly(audioOnly, generation)
                connectToResolvedAddress(boundUrl(url), codecMime, width, height, fps, generation)
            }
        }
    }

    fun listen(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        audioOnly: Boolean = false,
        shouldContinue: () -> Boolean = { true },
    ) {
        require(url.startsWith("srt://")) { "shin expects an SRT URL" }
        synchronized(operationLock) {
            // Caller and listener share one native SRT transport. establishSession()
            // performs an explicit disconnect-before-relisten via
            // beginSession(generation), so a stale listener socket can never
            // survive into the new session. Callers must not start a second
            // listen without going through establishSession/disconnect.
            establishSession("listener") { generation ->
                if (!shouldContinue()) return@establishSession false
                SrtNativeBridge.setAudioOnly(audioOnly, generation)
                SrtNativeBridge.listen(boundUrl(url), codecMime, width, height, fps, generation)
            }
        }
    }

    fun listenAdbTcp(
        port: Int,
        token: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        audioOnly: Boolean = false,
        shouldContinue: () -> Boolean = { true },
    ) {
        require(port in 1..65535) { "Invalid ADB TCP port" }
        require(token.length in AdbTcpProtocol.MIN_TOKEN_BYTES..AdbTcpProtocol.MAX_TOKEN_BYTES) {
            "Invalid ADB reservation token"
        }
        synchronized(operationLock) {
            establishSession("ADB TCP listener") { generation ->
                if (!shouldContinue()) return@establishSession false
                SrtNativeBridge.setAudioOnly(audioOnly, generation)
                val adbUrl = "adb://127.0.0.1:$port?token=$token"
                SrtNativeBridge.listen(adbUrl, codecMime, width, height, fps, generation)
            }
        }
    }

    fun setAudioOnly(audioOnly: Boolean) {
        val generation = synchronized(stateLock) { sessionGeneration.get() }
        if (generation > 0L) {
            SrtNativeBridge.setAudioOnly(audioOnly, generation)
        }
    }

    override fun sendVideoAccessUnit(accessUnit: EncodedAccessUnit): SrtSendResult {
        // Snapshot session state under lock; do not hold stateLock across the
        // JNI sendVideo() call so a concurrent disconnect() never blocks behind
        // a slow native mux/send. Stats are committed under lock only if the
        // generation still owns the session (bounded, no queues held across JNI).
        val generation: Long
        val wasConnected: Boolean
        synchronized(stateLock) {
            generation = sessionGeneration.get()
            wasConnected = connected
        }
        if (!wasConnected) return SrtSendResult(false, generation)
        if (accessUnit.encoderFailure) {
            // MediaCodec asynchronous failures mean the current camera surface/codec
            // session is no longer usable. Mark only the generation that observed the
            // error as failed so MainActivity's existing reconnect path can rebuild it.
            markSendFailure(generation)
            return SrtSendResult(false, generation, recoveryRequired = true)
        }
        val status = SrtNativeBridge.sendVideo(
            accessUnit.data,
            accessUnit.presentationTimeUs,
            accessUnit.flags,
            generation,
        )
        if (status == SrtNativeBridge.NEEDS_IDR || status == SrtNativeBridge.SKIPPED) {
            return SrtSendResult(false, generation, requestKeyframe = status == SrtNativeBridge.NEEDS_IDR)
        }
        val sent = status == SrtNativeBridge.ACCEPTED
        val isCodecConfig = (accessUnit.flags and BUFFER_FLAG_CODEC_CONFIG) != 0
        if (sent) {
            if (!isCodecConfig) {
                synchronized(stateLock) {
                    if (sessionGeneration.get() == generation) {
                        accessUnitsSent.incrementAndGet()
                        if ((accessUnit.flags and BUFFER_FLAG_KEY_FRAME) != 0) {
                            keyframesSent.incrementAndGet()
                        }
                        bytesSent.addAndGet(accessUnit.data.size.toLong())
                        lastPresentationTimeUs.updateAndGet { current ->
                            maxOf(current, accessUnit.presentationTimeUs)
                        }
                    }
                }
            }
        } else {
            markNativeSendFailure(generation)
        }
        return SrtSendResult(sent, generation, recoveryRequired = !sent)
    }

    override fun sendAudioAccessUnit(accessUnit: EncodedAccessUnit): SrtSendResult {
        // Same lock discipline as video: snapshot under lock, native call
        // unlocked, stats commit under lock. Never hold stateLock across JNI.
        val generation: Long
        val wasConnected: Boolean
        synchronized(stateLock) {
            generation = sessionGeneration.get()
            wasConnected = connected
        }
        if (!wasConnected) return SrtSendResult(false, generation)
        if (accessUnit.encoderFailure) {
            // A runtime AAC codec failure is terminal for this media session. Do not
            // send the sentinel into MPEG-TS; force the existing reconnect path to
            // rebuild both the transport and encoder resources instead.
            markSendFailure(generation)
            return SrtSendResult(false, generation, recoveryRequired = true)
        }
        val sent = SrtNativeBridge.sendAudio(
            accessUnit.data,
            accessUnit.presentationTimeUs,
            accessUnit.flags,
            generation,
        )
        val isCodecConfig = (accessUnit.flags and BUFFER_FLAG_CODEC_CONFIG) != 0
        if (sent) {
            if (!isCodecConfig) {
                synchronized(stateLock) {
                    if (sessionGeneration.get() == generation) {
                        audioAccessUnitsSent.incrementAndGet()
                        bytesSent.addAndGet(accessUnit.data.size.toLong())
                        lastPresentationTimeUs.updateAndGet { current ->
                            maxOf(current, accessUnit.presentationTimeUs)
                        }
                    }
                }
            }
        } else {
            markNativeSendFailure(generation)
        }
        return SrtSendResult(sent, generation, recoveryRequired = !sent)
    }

    fun isCurrentSessionGeneration(generation: Long): Boolean = synchronized(stateLock) {
        sessionGeneration.get() == generation
    }

    fun disconnect() {
        synchronized(stateLock) {
            val previous = sessionGeneration.get()
            val generation = nextSessionGeneration()
            sessionGeneration.set(generation)
            connected = false
            // Native generation invalidation and socket teardown are ordered before
            // any stale connect/listen can publish a replacement socket. A client
            // whose session was superseded by another client (e.g. a previous IRL
            // transport) must not tear down the newer native session.
            if (nativeSessionOwner.compareAndSet(previous, generation)) {
                SrtNativeBridge.disconnect(generation)
            }
        }
    }

    private fun connectToResolvedAddress(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        generation: Long,
    ): Boolean {
        for (candidateUrl in resolvedConnectUrls(url)) {
            if (!isCurrentSessionGeneration(generation)) return false
            if (SrtNativeBridge.connect(candidateUrl, codecMime, width, height, fps, generation)) {
                return true
            }
        }
        return false
    }

    private fun resolvedConnectUrls(url: String): List<String> {
        val uri = runCatching { URI(url) }.getOrNull() ?: return listOf(url)
        val host = uri.host ?: return listOf(url)
        val port = uri.port
        if (port <= 0) return listOf(url)

        val querySuffix = uri.rawQuery?.let { "?$it" }.orEmpty()
        return runCatching {
            InetAddress.getAllByName(host)
                .mapNotNull { address ->
                    address.hostAddress?.let { numericHost ->
                        "srt://${ConnectionTarget.bracketForUrl(numericHost)}:$port$querySuffix"
                    }
                }
                .distinct()
                .ifEmpty { listOf(url) }
        }.getOrElse { listOf(url) }
    }

    private inline fun establishSession(operationName: String, nativeOperation: (Long) -> Boolean) {
        check(SrtNativeBridge.isAvailable) {
            "Native SRT library unavailable: ${SrtNativeBridge.loadError?.message ?: "missing"}"
        }
        val generation = synchronized(stateLock) {
            connected = false
            nextSessionGeneration().also { generation ->
                sessionGeneration.set(generation)
                nativeSessionOwner.accumulateAndGet(generation, ::maxOf)
                SrtNativeBridge.beginSession(generation)
            }
        }
        val didConnect = nativeOperation(generation)
        val cancelled = synchronized(stateLock) {
            if (generation != sessionGeneration.get()) {
                true
            } else {
                check(didConnect) { "Native SRT bridge failed to $operationName" }
                resetStats()
                connected = true
                false
            }
        }
        if (cancelled) {
            // Cancelled connect/listen must clean up only its own stale native
            // session (generation), never the current generation which may belong
            // to a newer disconnect() that already invalidated this attempt.
            // operationLock is still held, so no replacement connect/listen has
            // published yet, but disconnect(current) would still invalidate the
            // newer Kotlin generation that disconnect() already installed.
            if (didConnect) SrtNativeBridge.disconnect(generation)
            error("SRT $operationName was cancelled")
        }
    }

    private fun resetStats() {
        accessUnitsSent.set(0)
        audioAccessUnitsSent.set(0)
        keyframesSent.set(0)
        bytesSent.set(0)
        sendFailures.set(0)
        lastPresentationTimeUs.set(0)
    }

    private fun markSendFailure(generation: Long) {
        synchronized(stateLock) {
            if (sessionGeneration.get() == generation) {
                connected = false
            }
        }
    }

    private fun markNativeSendFailure(generation: Long) {
        synchronized(stateLock) {
            if (sessionGeneration.get() == generation) {
                sendFailures.incrementAndGet()
                connected = false
            }
        }
    }

    companion object {
        // The native session is process-global and rejects generations older than
        // its current one, so generations must be unique across client instances
        // (IRL creates one client per connect attempt; activities can be recreated).
        private val sessionGenerations = AtomicLong()
        private val nativeSessionOwner = AtomicLong()
        private fun nextSessionGeneration(): Long = sessionGenerations.incrementAndGet()

        private const val BUFFER_FLAG_KEY_FRAME = 1
        private const val BUFFER_FLAG_CODEC_CONFIG = 2
    }
}

private object SrtNativeBridge {
    @Volatile var loadError: Throwable? = null
        private set
    val isAvailable: Boolean
        get() = loadError == null

    init {
        try {
            System.loadLibrary("openstream_srt")
        } catch (error: Throwable) {
            // 16KB-page misalignment or missing ABI must surface as a warning,
            // never crash the app on first connect/listen/disconnect.
            loadError = error
            android.util.Log.e("OpenStreamSrt", "Native SRT library failed to load", error)
        }
    }

    private inline fun <T> guardOr(default: T, block: () -> T): T {
        if (loadError != null) return default
        return try {
            block()
        } catch (error: UnsatisfiedLinkError) {
            loadError = error
            android.util.Log.e("OpenStreamSrt", "Native SRT call failed; library unavailable", error)
            default
        }
    }

    fun telemetry(sessionGeneration: Long): DoubleArray? = guardOr(null) {
        nativeTelemetry(sessionGeneration)
    }
    private external fun nativeTelemetry(sessionGeneration: Long): DoubleArray?

    fun beginSession(sessionGeneration: Long) {
        guardOr(Unit) { nativeBeginSession(sessionGeneration) }
    }
    fun setAudioOnly(audioOnly: Boolean, sessionGeneration: Long) {
        guardOr(Unit) { nativeSetAudioOnly(audioOnly, sessionGeneration) }
    }
    fun connect(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        sessionGeneration: Long,
    ): Boolean = guardOr(false) {
        nativeConnect(url, codecMime, width, height, fps, sessionGeneration)
    }
    fun listen(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        sessionGeneration: Long,
    ): Boolean = guardOr(false) {
        nativeListen(url, codecMime, width, height, fps, sessionGeneration)
    }
    // VideoSendStatus in openstream_srt.cpp
    private const val FAILED = 0
    const val ACCEPTED = 1
    const val NEEDS_IDR = 2
    const val SKIPPED = 3

    fun sendVideo(
        data: ByteArray,
        presentationTimeUs: Long,
        flags: Int,
        sessionGeneration: Long,
    ): Int = guardOr(FAILED) {
        nativeSendVideo(data, presentationTimeUs, flags, sessionGeneration)
    }
    fun sendAudio(
        data: ByteArray,
        presentationTimeUs: Long,
        flags: Int,
        sessionGeneration: Long,
    ): Boolean = guardOr(false) {
        nativeSendAudio(data, presentationTimeUs, flags, sessionGeneration)
    }
    fun disconnect(sessionGeneration: Long) {
        guardOr(Unit) { nativeDisconnect(sessionGeneration) }
    }
    /** "AUTH:", "CONFIG:" or "TRANSIENT:" prefixed; never contains the URL or credentials. */
    fun connectError(): String =
        guardOr("CONFIG: Native SRT library unavailable") { nativeConnectError() }
    fun stats(sessionGeneration: Long): LongArray? =
        guardOr(null) { nativeStats(sessionGeneration)?.takeIf { it.size == 5 } }

    private external fun nativeBeginSession(sessionGeneration: Long)
    private external fun nativeSetAudioOnly(audioOnly: Boolean, sessionGeneration: Long)
    private external fun nativeConnect(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        sessionGeneration: Long,
    ): Boolean
    private external fun nativeListen(
        url: String,
        codecMime: String,
        width: Int,
        height: Int,
        fps: Int,
        sessionGeneration: Long,
    ): Boolean
    private external fun nativeSendVideo(
        data: ByteArray,
        presentationTimeUs: Long,
        flags: Int,
        sessionGeneration: Long,
    ): Int
    private external fun nativeSendAudio(
        data: ByteArray,
        presentationTimeUs: Long,
        flags: Int,
        sessionGeneration: Long,
    ): Boolean
    private external fun nativeDisconnect(sessionGeneration: Long)
    private external fun nativeConnectError(): String
    private external fun nativeStats(sessionGeneration: Long): LongArray?
}
