package dev.openstream.app.screen

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.Looper
import android.util.Log
import dev.openstream.app.audio.PcmProcessor
import dev.openstream.app.audio.ResolvedScreenAudio
import dev.openstream.app.audio.ScreenAudioMode
import dev.openstream.app.audio.ScreenAudioPipeline
import dev.openstream.app.audio.ScreenAudioPolicy
import dev.openstream.app.encoder.EncodedAccessUnit
import dev.openstream.app.stream.StreamConfig
import java.util.Locale

/**
 * Coordinates screen-share audio mode, ScreenAudioPipeline lifecycle, post-share mute
 * persistence, content visibility, and plain privacy status/notification updates so
 * MainActivity stays small.
 */
internal class ScreenShareSession(
    context: Context,
    private val screenCapture: ScreenCaptureController,
    private val onUiStateChanged: () -> Unit,
    private val onAudioSilenceChanged: (Boolean) -> Unit,
    private val onNoticeToast: (String) -> Unit,
) {
    private val context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var pipeline: ScreenAudioPipeline? = null
    @Volatile var requestedMode: ScreenAudioMode = ScreenAudioMode.MICROPHONE
        private set
    @Volatile private var lastNonMutedMode: ScreenAudioMode = ScreenAudioMode.MICROPHONE
    @Volatile private var micMutedBeforeShare: Boolean = false
    @Volatile private var carryPostShareMicMuted: Boolean = false
    @Volatile var contentVisible: Boolean = true
        private set
    @Volatile private var runtimeWarning: String? = null

    val activeMeter: PcmProcessor? get() = pipeline?.meter

    val isMuted: Boolean
        get() = resolveCurrent().muted

    fun hasRecordAudioPermission(): Boolean =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun defaultStartMode(micEnabledInSettings: Boolean, micMuted: Boolean): ScreenAudioMode =
        ScreenAudioPolicy.defaultModeForNewShare(micEnabledInSettings, micMuted)

    fun prepareStart(chosenMode: ScreenAudioMode, micMutedBeforeShare: Boolean) {
        synchronized(lock) {
            this.micMutedBeforeShare = micMutedBeforeShare
            requestedMode = chosenMode
            lastNonMutedMode = if (chosenMode != ScreenAudioMode.MUTED) chosenMode else ScreenAudioMode.MICROPHONE
            carryPostShareMicMuted = ScreenAudioPolicy.postShareMicMutedForMode(
                currentMicMuted = micMutedBeforeShare,
                chosenMode = chosenMode,
            )
            contentVisible = true
            runtimeWarning = null
        }
    }

    fun initialNotificationText(): String =
        ScreenAudioPolicy.notificationText(resolveCurrent(), contentVisible, runtimeWarning)

    fun shouldRequestMicrophoneFgs(): Boolean {
        val resolved = resolveCurrent()
        return resolved.captureMic && hasRecordAudioPermission()
    }

    fun onProjectionReady(
        projection: MediaProjection,
        streamConfig: StreamConfig,
        onEncodedAccessUnit: (EncodedAccessUnit) -> Unit,
    ) {
        val hasPermission = hasRecordAudioPermission()
        synchronized(lock) {
            runtimeWarning = null
        }
        if (!hasPermission) {
            if (requestedMode != ScreenAudioMode.MUTED) {
                setWarningAndNotify(ScreenAudioPolicy.NOTICE_PERMISSION_DENIED, toast = true)
            } else {
                pushNotificationAndUi()
            }
            return
        }

        val audioPipeline = ScreenAudioPipeline(
            context = context,
            mediaProjection = projection,
            sampleRate = streamConfig.audioSampleRate,
            channelCount = streamConfig.audioChannelCount,
            bitrate = streamConfig.audioBitrate,
            initialMode = requestedMode,
            onSilenceStateChanged = onAudioSilenceChanged,
            onAudioNoticeChanged = { notice ->
                mainHandler.post {
                    setWarningAndNotify(notice, toast = notice != null)
                }
            },
            onEncodedAccessUnit = onEncodedAccessUnit,
        )
        val previous = synchronized(lock) {
            val old = pipeline
            pipeline = audioPipeline
            old
        }
        runCatching { previous?.stop() }
        try {
            audioPipeline.start()
            pushNotificationAndUi()
        } catch (error: Throwable) {
            Log.w(TAG, "Screen audio pipeline failed to start; continuing video without audio", error)
            synchronized(lock) {
                if (pipeline === audioPipeline) pipeline = null
            }
            runCatching { audioPipeline.stop() }
            setWarningAndNotify("Audio couldn't start; sharing video without audio", toast = true)
        }
    }

    fun setModeLive(nextMode: ScreenAudioMode) {
        synchronized(lock) {
            requestedMode = nextMode
            if (nextMode != ScreenAudioMode.MUTED) {
                lastNonMutedMode = nextMode
            }
            carryPostShareMicMuted = ScreenAudioPolicy.postShareMicMutedForMode(
                currentMicMuted = carryPostShareMicMuted,
                chosenMode = nextMode,
            )
            runtimeWarning = null
        }
        val resolved = resolveCurrent()
        if (nextMode != ScreenAudioMode.MUTED && !hasRecordAudioPermission()) {
            setWarningAndNotify(ScreenAudioPolicy.NOTICE_PERMISSION_DENIED, toast = true)
            return
        }
        pipeline?.setMode(nextMode)
        if (resolved.notice != null) {
            setWarningAndNotify(resolved.notice, toast = true)
        } else {
            pushNotificationAndUi()
        }
    }

    fun setMuted(muteOn: Boolean) {
        val nextMode: ScreenAudioMode
        synchronized(lock) {
            val (toggled, remembered) = ScreenAudioPolicy.toggleMute(
                current = requestedMode,
                lastNonMuted = lastNonMutedMode,
                muteOn = muteOn,
            )
            nextMode = toggled
            lastNonMutedMode = remembered
            requestedMode = nextMode
            carryPostShareMicMuted = ScreenAudioPolicy.postShareMicMutedForMuteToggle(
                micMutedBeforeShare = micMutedBeforeShare,
                restoredMode = nextMode,
                muteOn = muteOn,
            )
            runtimeWarning = null
        }
        val resolved = resolveCurrent()
        if (nextMode != ScreenAudioMode.MUTED && !hasRecordAudioPermission()) {
            setWarningAndNotify(ScreenAudioPolicy.NOTICE_PERMISSION_DENIED, toast = true)
            return
        }
        pipeline?.setMode(nextMode)
        if (resolved.notice != null) {
            setWarningAndNotify(resolved.notice, toast = true)
        } else {
            pushNotificationAndUi()
        }
    }

    fun onContentVisibilityChanged(visible: Boolean) {
        contentVisible = visible
        pushNotificationAndUi()
    }

    /** Phase 1 of shared-deadline teardown: non-blocking stop signal to audio threads. */
    fun signalAudioStop() {
        val active = synchronized(lock) { pipeline }
        runCatching { active?.beginStop() }
    }

    /** Phase 2 of shared-deadline teardown: joins within [remainingMs] and releases recorders/codec. */
    fun finishAudioStop(remainingMs: Long) {
        val active = synchronized(lock) {
            val current = pipeline
            pipeline = null
            current
        }
        runCatching { active?.finishStop(remainingMs) }
        onAudioSilenceChanged(false)
    }

    fun releaseAudio() {
        signalAudioStop()
        finishAudioStop(ScreenCaptureTeardown.DEFAULT_TEARDOWN_DEADLINE_MS)
    }

    /**
     * Returns the camera [micMuted] state to carry back after the share ends.
     */
    fun postShareMicMuted(): Boolean = synchronized(lock) { carryPostShareMicMuted }

    fun reset() {
        releaseAudio()
        synchronized(lock) {
            contentVisible = true
            runtimeWarning = null
        }
    }

    fun resolveCurrent(): ResolvedScreenAudio {
        val refused = pipeline?.isPlaybackCaptureRefused == true
        return ScreenAudioPolicy.resolve(
            requested = requestedMode,
            muted = requestedMode == ScreenAudioMode.MUTED,
            hasRecordAudioPermission = hasRecordAudioPermission(),
            playbackCaptureAvailable = !refused,
        )
    }

    fun audioInputLabel(): String =
        ScreenAudioPolicy.inputLabel(resolveCurrent(), hasRecordAudioPermission())

    fun statusDetail(): String =
        ScreenAudioPolicy.statusSummary(resolveCurrent(), contentVisible, runtimeWarning)

    fun liveStatusDetail(megabits: Double, sendFailures: Long, adaptiveFeedback: String): String {
        val summary = statusDetail()
        val tail = adaptiveFeedback.takeIf { it.isNotBlank() }?.let { ", $it" }.orEmpty()
        return String.format(Locale.US, "%s · %.1f Mb sent, %d errors%s", summary, megabits, sendFailures, tail)
    }

    private fun setWarningAndNotify(warning: String?, toast: Boolean) {
        runtimeWarning = warning
        pushNotificationAndUi()
        if (toast && warning != null) {
            onNoticeToast(warning)
        }
    }

    private fun pushNotificationAndUi() {
        val resolved = resolveCurrent()
        val text = ScreenAudioPolicy.notificationText(resolved, contentVisible, runtimeWarning)
        screenCapture.updateNotification(
            text = text,
            includeMicrophone = resolved.captureMic && hasRecordAudioPermission(),
        )
        if (Looper.myLooper() == Looper.getMainLooper()) {
            onUiStateChanged()
        } else {
            mainHandler.post { onUiStateChanged() }
        }
    }

    companion object {
        private const val TAG = "OpenStreamScreenSession"
    }
}
