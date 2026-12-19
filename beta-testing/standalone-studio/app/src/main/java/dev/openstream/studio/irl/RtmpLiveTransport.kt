package dev.openstream.studio.irl

import android.media.MediaCodec
import com.pedro.common.ConnectChecker
import com.pedro.rtmp.rtmp.RtmpClient
import dev.openstream.studio.encoder.EncodedAccessUnit
import java.nio.ByteBuffer

/** One publishing attempt. The service creates a new transport when retrying. */
class RtmpLiveTransport : LiveTransport {
    private val lock = Any()
    private var session: Session? = null
    private var disconnected = false

    override fun connect(publishUrl: String, video: LiveVideoParams, audio: LiveAudioParams, listener: LiveTransportListener) {
        synchronized(lock) {
            if (disconnected || session != null) return
            val current = Session(publishUrl, listener, rtmpQueueThreshold(video.fps, audio))
            session = current
            current.client = RtmpClient(object : ConnectChecker {
                override fun onConnectionStarted(url: String) = Unit
                override fun onAuthSuccess() = Unit

                override fun onConnectionSuccess() {
                    val connectedListener = synchronized(lock) {
                        current.listener.takeIf { current.gate.onConnected() }
                    }
                    connectedListener?.onConnected()
                }

                override fun onConnectionFailed(reason: String) = fail(current, FailureClassifier.classify(reason))

                override fun onAuthError() = fail(current, LiveFailure.AUTH)

                override fun onNewBitrate(bitrate: Long) {
                    synchronized(lock) { current.gate.onBitrate(bitrate) }
                }

                override fun onDisconnect() {
                    val disconnectedListener = synchronized(lock) {
                        if (!current.gate.onDisconnected()) return
                        session = null
                        current.listener
                    }
                    disconnectedListener.onDisconnected()
                }
            }).apply {
                tlsHostVerification = true
                setReTries(0)
                setLogs(false)
                // Allow brief cellular jitter (~4s at 1080p60+AAC) without premature P-frame drops.
                resizeCache(maxOf(current.congestionThreshold * 16, 480))
                setVideoResolution(video.width, video.height)
                setFps(video.fps)
                setAudioInfo(audio.sampleRate, audio.channelCount > 1)
                // Keeps AAC out of onMetaData so ingests do not wait for audio that never comes.
                setOnlyVideo(!audio.enabled)
                // RootEncoder otherwise ignores read errors on an established connection.
                shouldFailOnRead = true
            }
        }
    }

    override fun sendVideo(accessUnit: EncodedAccessUnit) {
        send(accessUnit, video = true)
    }

    override fun trySendVideo(accessUnit: EncodedAccessUnit): Boolean = send(accessUnit, video = true)

    override fun sendAudio(accessUnit: EncodedAccessUnit) {
        send(accessUnit, video = false)
    }

    private fun send(accessUnit: EncodedAccessUnit, video: Boolean): Boolean {
        var failedSession: Session? = null
        var failure = LiveFailure.TRANSIENT
        var accepted = true
        synchronized(lock) {
            val current = session ?: return false
            try {
                val config = if (video) current.gate.videoConfig(accessUnit) else null
                if (config != null) {
                    // 2.8.1 publishes metadata without waiting for AVC info. Connect only after
                    // config; H264Packet.sendVideoInfo removes these Annex-B start codes.
                    current.client.setVideoInfo(ByteBuffer.wrap(config.sps), ByteBuffer.wrap(config.pps), null)
                    if (current.gate.startConnection()) {
                        val url = current.publishUrl
                        current.publishUrl = null
                        current.client.connect(url)
                    }
                } else if (current.gate.canSend(accessUnit)) {
                    // AacPacket derives AudioSpecificConfig from setAudioInfo, so AAC config
                    // units are consumed by the gate rather than sent as audio media.
                    val buffer = ByteBuffer.wrap(accessUnit.data)
                    val info = MediaCodec.BufferInfo().apply {
                        set(0, accessUnit.data.size, accessUnit.presentationTimeUs, accessUnit.flags)
                    }
                    if (video) {
                        if (!current.firstVideoAccepted) {
                            val before = current.client.getItemsInCache().toLong() +
                                current.client.sentVideoFrames + current.client.droppedVideoFrames
                            current.client.sendVideo(buffer, info)
                            val after = current.client.getItemsInCache().toLong() +
                                current.client.sentVideoFrames + current.client.droppedVideoFrames
                            accepted = after > before
                            if (accepted) current.firstVideoAccepted = true
                        } else {
                            current.client.sendVideo(buffer, info)
                        }
                    } else {
                        current.client.sendAudio(buffer, info)
                    }
                } else {
                    accepted = false
                }
            } catch (error: Exception) {
                failedSession = current
                failure = FailureClassifier.classify(error.message.orEmpty())
                accepted = false
            }
        }
        failedSession?.let { fail(it, failure) }
        return accepted
    }

    override fun stats(): LiveTransportStats = synchronized(lock) {
        val current = session ?: return LiveTransportStats()
        if (!current.gate.isConnected) return LiveTransportStats()
        val queued = current.client.getItemsInCache()
        val congested = updateCongestionLocked(current, queued)
        LiveTransportStats(
            sentBitrate = current.gate.sentBitrate,
            // cacheSize is the capacity; getItemsInCache is the current queue depth.
            queuedFrames = queued,
            droppedVideoFrames = current.client.droppedVideoFrames,
            congested = congested,
        )
    }

    override fun isCongested(): Boolean = synchronized(lock) {
        val current = session ?: return false
        if (!current.gate.isConnected) return false
        updateCongestionLocked(current, current.client.getItemsInCache())
    }

    private fun updateCongestionLocked(current: Session, queued: Int): Boolean {
        val high = minOf(current.congestionThreshold, current.client.cacheSize)
        val low = minOf(current.lowWatermark, high)
        if (queued >= high) {
            current.congested = true
        } else if (queued <= low) {
            current.congested = false
        }
        return current.congested
    }

    override fun disconnect() {
        val client = synchronized(lock) {
            if (disconnected) return
            disconnected = true
            val current = session ?: return
            current.gate.disconnect()
            current.publishUrl = null
            current.client
        }
        // RootEncoder closes asynchronously and calls onDisconnect when local teardown finishes.
        client.disconnect()
    }

    private fun fail(current: Session, failure: LiveFailure) {
        val listener = synchronized(lock) {
            if (!current.gate.onFailed()) return
            current.publishUrl = null
            current.listener
        }
        // Server descriptions and exception messages can echo the publish URL or stream key.
        listener.onFailed(rtmpFailureMessage(failure), failure)
    }

    private class Session(
        var publishUrl: String?,
        val listener: LiveTransportListener,
        val congestionThreshold: Int,
    ) {
        val lowWatermark: Int = rtmpQueueLowWatermark(congestionThreshold)
        val gate = RtmpPublishGate()
        var congested = false
        var firstVideoAccepted = false
        lateinit var client: RtmpClient
    }
}

// The sender queue includes AAC and video. Flag about a quarter second of backlog.
internal fun rtmpQueueThreshold(fps: Int, audio: LiveAudioParams): Int {
    val audioFps = if (audio.enabled) audio.sampleRate / 1024.0 else 0.0
    return kotlin.math.ceil((fps + audioFps) / 4).toInt()
}

// Resume draining once the RTMP queue drops to ~100ms (~40% of high watermark) to avoid chatter.
internal fun rtmpQueueLowWatermark(highWatermark: Int): Int =
    maxOf(4, (highWatermark * 2) / 5).coerceAtMost(highWatermark)

/** Android-free decisions; the transport holds its lock for every access to this state. */
internal class RtmpPublishGate {
    private enum class Phase { WAITING_FOR_CONFIG, CONNECTING, CONNECTED, FAILED, DISCONNECTING, CLOSED }

    private var phase = Phase.WAITING_FOR_CONFIG
    private var hasVideoConfig = false
    val isConnected: Boolean get() = phase == Phase.CONNECTED
    var sentBitrate = 0L
        private set

    fun videoConfig(unit: EncodedAccessUnit): AvcConfig? {
        if (!acceptsMedia() || unit.encoderFailure || unit.flags and CODEC_CONFIG == 0) return null
        val config = AvcConfig.split(unit.data) ?: return null
        hasVideoConfig = true
        return config
    }

    fun startConnection(): Boolean {
        if (phase != Phase.WAITING_FOR_CONFIG || !hasVideoConfig) return false
        phase = Phase.CONNECTING
        return true
    }

    fun onConnected(): Boolean {
        if (phase != Phase.CONNECTING) return false
        phase = Phase.CONNECTED
        return true
    }

    fun canSend(unit: EncodedAccessUnit): Boolean = isConnected && hasVideoConfig &&
        !unit.encoderFailure && unit.flags and CODEC_CONFIG == 0 && unit.data.isNotEmpty()

    fun onBitrate(bitrate: Long) {
        if (isConnected) sentBitrate = bitrate.coerceAtLeast(0)
    }

    fun onFailed(): Boolean {
        if (!acceptsMedia()) return false
        phase = Phase.FAILED
        sentBitrate = 0
        return true
    }

    fun disconnect() {
        if (phase == Phase.CLOSED || phase == Phase.DISCONNECTING) return
        phase = Phase.DISCONNECTING
        sentBitrate = 0
    }

    fun onDisconnected(): Boolean {
        if (phase != Phase.DISCONNECTING) return false
        phase = Phase.CLOSED
        return true
    }

    private fun acceptsMedia(): Boolean = phase == Phase.WAITING_FOR_CONFIG ||
        phase == Phase.CONNECTING || phase == Phase.CONNECTED

    private companion object {
        // MediaCodec.BUFFER_FLAG_CODEC_CONFIG; keep Android classes out of the decision helper.
        const val CODEC_CONFIG = 2
    }
}

internal fun rtmpFailureMessage(failure: LiveFailure): String = when (failure) {
    LiveFailure.AUTH -> "RTMP authentication failed. Check the stream key and publishing permissions."
    LiveFailure.CONFIG -> "RTMP server or TLS configuration failed."
    LiveFailure.TRANSIENT -> "RTMP connection or send failed."
}
