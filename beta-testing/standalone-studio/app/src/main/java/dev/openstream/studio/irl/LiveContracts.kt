package dev.openstream.studio.irl

import android.view.Surface
import dev.openstream.studio.camera.CameraLens
import dev.openstream.studio.encoder.EncodedAccessUnit

/*
 * Shared contracts for IRL Live. Transports, the foreground service and the UI
 * are built independently against these types; change them only deliberately.
 */

data class LiveVideoParams(
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrate: Int,
    val keyframeIntervalSeconds: Int = 2,
    val highQualityMode: Boolean = false,
    val preferVbr: Boolean = false,
)

/** [enabled] is false when the stream is video-only (e.g. microphone permission denied). */
data class LiveAudioParams(
    val sampleRate: Int = 48_000,
    val channelCount: Int = 2,
    val bitrate: Int = 192_000,
    val enabled: Boolean = true,
)

data class LiveTransportStats(
    val sentBitrate: Long = 0,
    val queuedFrames: Int = 0,
    val droppedVideoFrames: Long = 0,
    val congested: Boolean = false,
    val pendingCacheMs: Long = 0,
    val viewerDelaySeconds: Int = -1,
    val viewerTargetSeconds: Int = 45,
    val viewerState: String = "",
)

interface LiveTransportListener {
    /** Publishing accepted by the ingest server. */
    fun onConnected()

    /** Connect or send failed; [failure] decides whether the session retries. */
    fun onFailed(reason: String, failure: LiveFailure)

    /** Transport closed after a local disconnect(). */
    fun onDisconnected()
}

/**
 * Outbound publisher fed with already-encoded media. Implementations must be
 * thread-safe: video and audio arrive on separate encoder threads, and calls
 * after disconnect() are ignored. Codec-config units (BUFFER_FLAG_CODEC_CONFIG)
 * are delivered through sendVideo/sendAudio and must be consumed as config.
 */
interface LiveTransport {
    /** True when the transport persists & retries across network drops without session teardown. */
    val handlesReconnectInternally: Boolean get() = false

    fun connect(publishUrl: String, video: LiveVideoParams, audio: LiveAudioParams, listener: LiveTransportListener)
    fun sendVideo(accessUnit: EncodedAccessUnit)
    /** Sends video and returns false if the sender is not yet ready and discarded it. */
    fun trySendVideo(accessUnit: EncodedAccessUnit): Boolean {
        sendVideo(accessUnit)
        return true
    }
    fun sendAudio(accessUnit: EncodedAccessUnit)
    fun stats(): LiveTransportStats
    /** Non-consuming congestion check for high-frequency cache drain loops. */
    fun isCongested(): Boolean = stats().congested
    /** Called on default network change for transports that handle reconnects internally. */
    fun onNetworkChanged() {}
    /** Requests the remote relay/receiver to clear its playout cache down to the 20s backup. */
    fun clearCache(): Boolean = false
    fun disconnect()
}

sealed class LiveStatus {
    data object Idle : LiveStatus()
    data object Connecting : LiveStatus()
    data class Live(val startedAtElapsedMs: Long) : LiveStatus()
    data class Reconnecting(val retryInSeconds: Long, val reason: String) : LiveStatus()
    data class Error(val message: String) : LiveStatus()
}

data class LiveHud(
    val status: LiveStatus = LiveStatus.Idle,
    val targetBitrate: Int = 0,
    val currentBitrate: Int = 0,
    val sentBitrate: Long = 0,
    val fps: Int = 0,
    val targetFps: Int = 0,
    val height: Int = 0,
    val queuedFrames: Int = 0,
    val congested: Boolean = false,
    val droppedThisSample: Long = 0,
    val statsSampled: Boolean = false,
    val droppedFrames: Long = 0,
    val network: String = "",
    val thermalWarning: Boolean = false,
    val muted: Boolean = false,
    val lens: CameraLens? = null,
    val cacheTargetSeconds: Int = 0,
    val cacheBufferedMs: Long = 0,
    val cacheBufferedBytes: Long = 0,
    val cacheDroppedGops: Long = 0,
    val cachePrimed: Boolean = true,
    val cameraFps: Int = 0,
    val cameraHeight: Int = 0,
    val viewerDelaySeconds: Int = -1,
    val viewerTargetSeconds: Int = 45,
    val viewerState: String = "",
)

internal enum class SenderHealth(val label: String) {
    WAITING("Waiting"), OK("OK"), CONGESTED("Congested"), LAGGING("Lagging"),
}

internal fun LiveHud.senderHealth(): SenderHealth = when {
    status !is LiveStatus.Live || !statsSampled -> SenderHealth.WAITING
    droppedThisSample > 0 || fps < targetFps * 0.85 || sentBitrate == 0L -> SenderHealth.LAGGING
    congested || currentBitrate < targetBitrate -> SenderHealth.CONGESTED
    else -> SenderHealth.OK
}

internal enum class StreamLook(val label: String) {
    BUFFERING("Buffering"),
    GOOD("Looking Good"),
    DEGRADING("Degrading"),
    BAD("Looking Bad"),
}

internal fun LiveHud.streamLook(): StreamLook = when {
    status !is LiveStatus.Live || !statsSampled || !cachePrimed -> StreamLook.BUFFERING
    droppedThisSample > 0 || fps < targetFps * 0.80 || sentBitrate == 0L ||
        (cameraFps > 0 && cameraFps < targetFps * 0.75) ||
        currentBitrate <= targetBitrate * 60L / 100 -> StreamLook.BAD
    congested || currentBitrate < targetBitrate || thermalWarning -> StreamLook.DEGRADING
    else -> StreamLook.GOOD
}

/** Local-binder API exposed by IrlStreamService to IrlActivity. */
interface IrlServiceApi {
    fun goLive(settings: LiveSettings)
    fun stopLive()
    fun attachPreview(surface: Surface?)
    fun availableLenses(): List<CameraLens>
    fun switchLens(lens: CameraLens)
    fun setMuted(muted: Boolean)
    fun addHudListener(listener: (LiveHud) -> Unit)
    fun removeHudListener(listener: (LiveHud) -> Unit)
    fun currentHud(): LiveHud
}
