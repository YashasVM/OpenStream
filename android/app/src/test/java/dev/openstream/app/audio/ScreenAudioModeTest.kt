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
}
