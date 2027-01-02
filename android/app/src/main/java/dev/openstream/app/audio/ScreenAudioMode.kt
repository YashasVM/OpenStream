package dev.openstream.app.audio

/**
 * Audio source choices available during Android 10+ screen sharing.
 */
enum class ScreenAudioMode(
    val wireValue: String,
    val label: String,
    val usesMicrophone: Boolean,
    val usesAppAudio: Boolean,
) {
    MICROPHONE("microphone", "Microphone", usesMicrophone = true, usesAppAudio = false),
    APP_AUDIO("app_audio", "App audio", usesMicrophone = false, usesAppAudio = true),
    BOTH("both", "Mic + App audio", usesMicrophone = true, usesAppAudio = true),
    MUTED("muted", "Muted", usesMicrophone = false, usesAppAudio = false);

    companion object {
        fun fromWireValue(value: String?): ScreenAudioMode =
            entries.firstOrNull { it.wireValue == value } ?: MICROPHONE
    }
}

/**
 * Effective screen-share audio state after applying mute, RECORD_AUDIO permission,
 * and Android AudioPlaybackCapture availability.
 */
internal data class ResolvedScreenAudio(
    val mode: ScreenAudioMode,
    val captureMic: Boolean,
    val captureAppAudio: Boolean,
    val muted: Boolean,
    val notice: String? = null,
)

/**
 * Pure choice, privacy, fallback, and UI copy rules for screen-share audio.
 */
internal object ScreenAudioPolicy {
    const val APPS_CAN_BLOCK_NOTE =
        "App audio captures media and game sound only. Some apps block capture and will be silent."

    const val NOTICE_PERMISSION_DENIED =
        "Audio permission denied; sharing video without audio"
    const val NOTICE_APP_AUDIO_FALLBACK_MIC =
        "App audio unavailable; using microphone only"
    const val NOTICE_APP_AUDIO_UNAVAILABLE =
        "App audio unavailable; sharing video without audio"

    /**
     * Privacy rule: app audio is always off until explicitly chosen by the user.
     */
    fun defaultModeForNewShare(
        micEnabledInSettings: Boolean,
        micMuted: Boolean,
    ): ScreenAudioMode =
        if (micEnabledInSettings && !micMuted) ScreenAudioMode.MICROPHONE else ScreenAudioMode.MUTED

    fun resolve(
        requested: ScreenAudioMode,
        muted: Boolean,
        hasRecordAudioPermission: Boolean,
        playbackCaptureAvailable: Boolean,
    ): ResolvedScreenAudio {
        if (muted || requested == ScreenAudioMode.MUTED) {
            return ResolvedScreenAudio(
                mode = ScreenAudioMode.MUTED,
                captureMic = false,
                captureAppAudio = false,
                muted = true,
                notice = null,
            )
        }
        if (!hasRecordAudioPermission) {
            return ResolvedScreenAudio(
                mode = ScreenAudioMode.MUTED,
                captureMic = false,
                captureAppAudio = false,
                muted = true,
                notice = NOTICE_PERMISSION_DENIED,
            )
        }
        if (requested.usesAppAudio && !playbackCaptureAvailable) {
            return if (requested == ScreenAudioMode.BOTH) {
                ResolvedScreenAudio(
                    mode = ScreenAudioMode.MICROPHONE,
                    captureMic = true,
                    captureAppAudio = false,
                    muted = false,
                    notice = NOTICE_APP_AUDIO_FALLBACK_MIC,
                )
            } else {
                ResolvedScreenAudio(
                    mode = ScreenAudioMode.MUTED,
                    captureMic = false,
                    captureAppAudio = false,
                    muted = true,
                    notice = NOTICE_APP_AUDIO_UNAVAILABLE,
                )
            }
        }
        return ResolvedScreenAudio(
            mode = requested,
            captureMic = requested.usesMicrophone,
            captureAppAudio = requested.usesAppAudio,
            muted = false,
            notice = null,
        )
    }

    /**
     * Toggles mute while preserving the last non-muted choice so unmuting returns to it.
     * Returns (nextMode, nextRememberedNonMutedMode).
     */
    fun toggleMute(
        current: ScreenAudioMode,
        lastNonMuted: ScreenAudioMode,
        muteOn: Boolean,
    ): Pair<ScreenAudioMode, ScreenAudioMode> {
        return if (muteOn) {
            val remembered = if (current != ScreenAudioMode.MUTED) current else lastNonMuted
            ScreenAudioMode.MUTED to remembered
        } else {
            val restored = when {
                current != ScreenAudioMode.MUTED -> current
                lastNonMuted != ScreenAudioMode.MUTED -> lastNonMuted
                else -> ScreenAudioMode.MICROPHONE
            }
            restored to restored
        }
    }

    fun inputLabel(resolved: ResolvedScreenAudio, hasRecordAudioPermission: Boolean): String =
        when {
            !hasRecordAudioPermission && resolved.notice != null -> "No audio (permission)"
            resolved.muted -> ScreenAudioMode.MUTED.label
            else -> resolved.mode.label
        }

    fun notificationText(
        resolved: ResolvedScreenAudio,
        contentVisible: Boolean,
        runtimeWarning: String? = null,
    ): String {
        val warning = runtimeWarning ?: resolved.notice
        val videoPrefix = if (contentVisible) "" else "Shared app hidden (paused) · "
        if (warning != null) {
            return "${videoPrefix}$warning"
        }
        val audioPart = when (resolved.mode) {
            ScreenAudioMode.MICROPHONE -> "Screen and microphone are live"
            ScreenAudioMode.APP_AUDIO -> "Screen and app audio are live (apps may block capture)"
            ScreenAudioMode.BOTH -> "Screen, microphone, and app audio are live"
            ScreenAudioMode.MUTED -> "Screen is live, audio is muted"
        }
        return "${videoPrefix}$audioPart"
    }

    fun statusSummary(
        resolved: ResolvedScreenAudio,
        contentVisible: Boolean,
        runtimeWarning: String? = null,
    ): String {
        val warning = runtimeWarning ?: resolved.notice
        val base = if (contentVisible) "Sharing screen" else "Shared app hidden (paused)"
        if (warning != null) {
            return "$base · $warning"
        }
        val audioPart = when (resolved.mode) {
            ScreenAudioMode.MICROPHONE -> "Microphone"
            ScreenAudioMode.APP_AUDIO -> "App audio (some apps block capture)"
            ScreenAudioMode.BOTH -> "Mic + App audio"
            ScreenAudioMode.MUTED -> "Muted"
        }
        return "$base · $audioPart"
    }
}
