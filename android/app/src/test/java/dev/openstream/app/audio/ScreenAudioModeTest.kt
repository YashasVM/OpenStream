package dev.openstream.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenAudioModeTest {
    @Test
    fun defaultModeForNewShareNeverEnablesAppAudio() {
        val micOn = ScreenAudioPolicy.defaultModeForNewShare(micEnabledInSettings = true, micMuted = false)
        assertEquals(ScreenAudioMode.MICROPHONE, micOn)
        assertFalse(micOn.usesAppAudio)

        val micMuted = ScreenAudioPolicy.defaultModeForNewShare(micEnabledInSettings = true, micMuted = true)
        assertEquals(ScreenAudioMode.MUTED, micMuted)
        assertFalse(micMuted.usesAppAudio)

        val micDisabled = ScreenAudioPolicy.defaultModeForNewShare(micEnabledInSettings = false, micMuted = false)
        assertEquals(ScreenAudioMode.MUTED, micDisabled)
        assertFalse(micDisabled.usesAppAudio)
    }

    @Test
    fun resolveHandlesAllFourChoicesWhenPermittedAndAvailable() {
        val mic = ScreenAudioPolicy.resolve(ScreenAudioMode.MICROPHONE, muted = false, hasRecordAudioPermission = true, playbackCaptureAvailable = true)
        assertEquals(ScreenAudioMode.MICROPHONE, mic.mode)
        assertTrue(mic.captureMic)
        assertFalse(mic.captureAppAudio)
        assertFalse(mic.muted)
        assertNull(mic.notice)

        val app = ScreenAudioPolicy.resolve(ScreenAudioMode.APP_AUDIO, muted = false, hasRecordAudioPermission = true, playbackCaptureAvailable = true)
        assertEquals(ScreenAudioMode.APP_AUDIO, app.mode)
        assertFalse(app.captureMic)
        assertTrue(app.captureAppAudio)
        assertFalse(app.muted)
        assertNull(app.notice)

        val both = ScreenAudioPolicy.resolve(ScreenAudioMode.BOTH, muted = false, hasRecordAudioPermission = true, playbackCaptureAvailable = true)
        assertEquals(ScreenAudioMode.BOTH, both.mode)
        assertTrue(both.captureMic)
        assertTrue(both.captureAppAudio)
        assertFalse(both.muted)
        assertNull(both.notice)

        val muted = ScreenAudioPolicy.resolve(ScreenAudioMode.MUTED, muted = false, hasRecordAudioPermission = true, playbackCaptureAvailable = true)
        assertEquals(ScreenAudioMode.MUTED, muted.mode)
        assertFalse(muted.captureMic)
        assertFalse(muted.captureAppAudio)
        assertTrue(muted.muted)
        assertNull(muted.notice)
    }

    @Test
    fun mutedDisablesBothInputsEvenIfModeIsBothOrAppAudio() {
        for (mode in ScreenAudioMode.entries) {
            val resolved = ScreenAudioPolicy.resolve(mode, muted = true, hasRecordAudioPermission = true, playbackCaptureAvailable = true)
            assertEquals(ScreenAudioMode.MUTED, resolved.mode)
            assertFalse(resolved.captureMic)
            assertFalse(resolved.captureAppAudio)
            assertTrue(resolved.muted)
        }
    }

    @Test
    fun deniedPermissionContinuesVideoOnlyWithClearNotice() {
        for (mode in listOf(ScreenAudioMode.MICROPHONE, ScreenAudioMode.APP_AUDIO, ScreenAudioMode.BOTH)) {
            val resolved = ScreenAudioPolicy.resolve(mode, muted = false, hasRecordAudioPermission = false, playbackCaptureAvailable = true)
            assertEquals(ScreenAudioMode.MUTED, resolved.mode)
            assertFalse(resolved.captureMic)
            assertFalse(resolved.captureAppAudio)
            assertTrue(resolved.muted)
            assertEquals(ScreenAudioPolicy.NOTICE_PERMISSION_DENIED, resolved.notice)
        }
    }

    @Test
    fun playbackCaptureRefusalFallsBackCleanly() {
        val bothFallback = ScreenAudioPolicy.resolve(
            requested = ScreenAudioMode.BOTH,
            muted = false,
            hasRecordAudioPermission = true,
            playbackCaptureAvailable = false,
        )
        assertEquals(ScreenAudioMode.MICROPHONE, bothFallback.mode)
        assertTrue(bothFallback.captureMic)
        assertFalse(bothFallback.captureAppAudio)
        assertEquals(ScreenAudioPolicy.NOTICE_APP_AUDIO_FALLBACK_MIC, bothFallback.notice)

        val appFallback = ScreenAudioPolicy.resolve(
            requested = ScreenAudioMode.APP_AUDIO,
            muted = false,
            hasRecordAudioPermission = true,
            playbackCaptureAvailable = false,
        )
        assertEquals(ScreenAudioMode.MUTED, appFallback.mode)
        assertFalse(appFallback.captureMic)
        assertFalse(appFallback.captureAppAudio)
        assertEquals(ScreenAudioPolicy.NOTICE_APP_AUDIO_UNAVAILABLE, appFallback.notice)

        val micUnaffected = ScreenAudioPolicy.resolve(
            requested = ScreenAudioMode.MICROPHONE,
            muted = false,
            hasRecordAudioPermission = true,
            playbackCaptureAvailable = false,
        )
        assertEquals(ScreenAudioMode.MICROPHONE, micUnaffected.mode)
        assertNull(micUnaffected.notice)
    }

    @Test
    fun toggleMuteRemembersAndRestoresPreviousActiveChoice() {
        val (muted1, remembered1) = ScreenAudioPolicy.toggleMute(ScreenAudioMode.BOTH, ScreenAudioMode.MICROPHONE, muteOn = true)
        assertEquals(ScreenAudioMode.MUTED, muted1)
        assertEquals(ScreenAudioMode.BOTH, remembered1)

        val (restored1, _) = ScreenAudioPolicy.toggleMute(muted1, remembered1, muteOn = false)
        assertEquals(ScreenAudioMode.BOTH, restored1)

        val (muted2, remembered2) = ScreenAudioPolicy.toggleMute(ScreenAudioMode.APP_AUDIO, ScreenAudioMode.MICROPHONE, muteOn = true)
        assertEquals(ScreenAudioMode.MUTED, muted2)
        assertEquals(ScreenAudioMode.APP_AUDIO, remembered2)

        val (restored2, _) = ScreenAudioPolicy.toggleMute(muted2, remembered2, muteOn = false)
        assertEquals(ScreenAudioMode.APP_AUDIO, restored2)

        val (restoredFromMuted, _) = ScreenAudioPolicy.toggleMute(ScreenAudioMode.MUTED, ScreenAudioMode.MUTED, muteOn = false)
        assertEquals(ScreenAudioMode.MICROPHONE, restoredFromMuted)
    }

    @Test
    fun statusAndNotificationPlainlyDescribeCaptureVisibilityAndBlockingCaveat() {
        val appResolved = ScreenAudioPolicy.resolve(ScreenAudioMode.APP_AUDIO, false, true, true)
        val appStatus = ScreenAudioPolicy.statusSummary(appResolved, contentVisible = true)
        val appNotif = ScreenAudioPolicy.notificationText(appResolved, contentVisible = true)
        assertTrue(appStatus.contains("App audio"))
        assertTrue(appStatus.contains("block capture"))
        assertTrue(appNotif.contains("app audio"))

        val hiddenNotif = ScreenAudioPolicy.notificationText(appResolved, contentVisible = false)
        val hiddenStatus = ScreenAudioPolicy.statusSummary(appResolved, contentVisible = false)
        assertTrue(hiddenNotif.contains("hidden"))
        assertTrue(hiddenStatus.contains("hidden"))

        val bothResolved = ScreenAudioPolicy.resolve(ScreenAudioMode.BOTH, false, true, true)
        assertTrue(ScreenAudioPolicy.notificationText(bothResolved, true).contains("microphone"))
        assertTrue(ScreenAudioPolicy.notificationText(bothResolved, true).contains("app audio"))

        assertTrue(ScreenAudioPolicy.APPS_CAN_BLOCK_NOTE.contains("block capture"))
        for (mode in ScreenAudioMode.entries) {
            assertEquals(mode, ScreenAudioMode.fromWireValue(mode.wireValue))
        }
        assertEquals(ScreenAudioMode.MICROPHONE, ScreenAudioMode.fromWireValue("unknown"))
        assertNotNull(ScreenAudioPolicy.inputLabel(appResolved, hasRecordAudioPermission = true))
    }

    @Test
    fun postShareMicMutedPreservesMuteSetBeforeOrDuringShareAndHandlesAppAudioAndRevokedConsent() {
        // 1. Muted before share: remains muted when starting default MUTED or APP_AUDIO.
        assertTrue(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = true, chosenMode = ScreenAudioMode.MUTED))
        assertTrue(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = true, chosenMode = ScreenAudioMode.APP_AUDIO))

        // 2. Muted during share: unmuted before -> user mutes via Mute toggle or picker -> stays muted after share ends.
        var carry = ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = false, chosenMode = ScreenAudioMode.MICROPHONE)
        assertFalse(carry)
        val (mutedMode, remembered) = ScreenAudioPolicy.toggleMute(ScreenAudioMode.MICROPHONE, ScreenAudioMode.MICROPHONE, muteOn = true)
        assertEquals(ScreenAudioMode.MUTED, mutedMode)
        carry = ScreenAudioPolicy.postShareMicMutedForMuteToggle(micMutedBeforeShare = false, restoredMode = mutedMode, muteOn = true)
        assertTrue(carry)

        // 3. Unmuted during share:
        //    (a) unmuting from muted back to MICROPHONE clears mute.
        val (unmutedMode, _) = ScreenAudioPolicy.toggleMute(mutedMode, remembered, muteOn = false)
        assertEquals(ScreenAudioMode.MICROPHONE, unmutedMode)
        carry = ScreenAudioPolicy.postShareMicMutedForMuteToggle(micMutedBeforeShare = false, restoredMode = unmutedMode, muteOn = false)
        assertFalse(carry)
        //    (b) muted before share -> explicitly choosing MICROPHONE or BOTH unmutes.
        assertFalse(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = true, chosenMode = ScreenAudioMode.MICROPHONE))
        assertFalse(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = true, chosenMode = ScreenAudioMode.BOTH))
        //    (c) muted before share -> started APP_AUDIO -> mute -> unmute back to APP_AUDIO still keeps mic muted.
        assertTrue(ScreenAudioPolicy.postShareMicMutedForMuteToggle(micMutedBeforeShare = true, restoredMode = ScreenAudioMode.APP_AUDIO, muteOn = false))
        //    (d) unmuted before share -> started APP_AUDIO -> mute -> unmute back to APP_AUDIO restores unmuted.
        assertFalse(ScreenAudioPolicy.postShareMicMutedForMuteToggle(micMutedBeforeShare = false, restoredMode = ScreenAudioMode.APP_AUDIO, muteOn = false))

        // 4. App audio only: not a mute when mic was unmuted before, and does not turn on a pre-muted mic.
        assertFalse(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = false, chosenMode = ScreenAudioMode.APP_AUDIO))
        assertTrue(ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = true, chosenMode = ScreenAudioMode.APP_AUDIO))

        // 5. Share ended by revoked consent after muting during share: mute is preserved before camera restarts.
        var revokedCarry = ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = false, chosenMode = ScreenAudioMode.BOTH)
        assertFalse(revokedCarry)
        revokedCarry = ScreenAudioPolicy.postShareMicMutedForMuteToggle(micMutedBeforeShare = false, restoredMode = ScreenAudioMode.MUTED, muteOn = true)
        assertTrue(revokedCarry)
        // Switching to APP_AUDIO while muted does not silently unmute the mic before consent revocation either.
        revokedCarry = ScreenAudioPolicy.postShareMicMutedForMode(currentMicMuted = revokedCarry, chosenMode = ScreenAudioMode.APP_AUDIO)
        assertTrue(revokedCarry)
    }
}
