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

    /**
     * Computes what camera [micMuted] should become after a screen share ends.
     *
     * - Picking [ScreenAudioMode.MUTED] carries mute over so ending the share never
     *   silently re-enables a microphone the user muted during the share.
     * - Picking [ScreenAudioMode.MICROPHONE] or [ScreenAudioMode.BOTH] explicitly enables
     *   the microphone (`false`).
     * - Picking [ScreenAudioMode.APP_AUDIO] is not a microphone mute/unmute, so it preserves
     *   [currentMicMuted] (neither muting an unmuted mic nor turning on a pre-muted mic).
     */
    fun postShareMicMutedForMode(
        currentMicMuted: Boolean,
        chosenMode: ScreenAudioMode,
    ): Boolean = when (chosenMode) {
        ScreenAudioMode.MUTED -> true
        ScreenAudioMode.MICROPHONE, ScreenAudioMode.BOTH -> false
        ScreenAudioMode.APP_AUDIO -> currentMicMuted
    }

    /**
     * Updates the post-share camera [micMuted] state when the user taps the Mute toggle
     * during a share. Muting always carries over (`true`); unmuting clears mute if the
     * restored mode uses the microphone, or restores [micMutedBeforeShare] if unmuting
     * back to [ScreenAudioMode.APP_AUDIO] so a pre-muted microphone is not turned on.
     */
    fun postShareMicMutedForMuteToggle(
        micMutedBeforeShare: Boolean,
        restoredMode: ScreenAudioMode,
        muteOn: Boolean,
    ): Boolean = when {
        muteOn -> true
        restoredMode.usesMicrophone -> false
        else -> micMutedBeforeShare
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
