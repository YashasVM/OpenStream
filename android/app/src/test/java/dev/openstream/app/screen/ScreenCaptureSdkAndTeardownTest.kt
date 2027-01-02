package dev.openstream.app.screen

import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCaptureSdkAndTeardownTest {
    @Test
    fun sdkGatingEnablesSingleAppAndCallbacksOnlyOnAndroid14Plus() {
        for (api in listOf(29, 30, 31, 32, 33)) {
            assertTrue("API $api should support AudioPlaybackCapture", ScreenCaptureSdk.supportsAppAudioPlaybackCapture(api))
            assertFalse("API $api must not call API 34 single-app config", ScreenCaptureSdk.supportsSingleAppChoice(api))
            assertFalse("API $api must not register API 34 content callbacks", ScreenCaptureSdk.supportsCapturedContentCallbacks(api))
        }
        for (api in listOf(34, 35)) {
            assertTrue(ScreenCaptureSdk.supportsAppAudioPlaybackCapture(api))
            assertTrue(ScreenCaptureSdk.supportsSingleAppChoice(api))
            assertTrue(ScreenCaptureSdk.supportsCapturedContentCallbacks(api))
        }
    }

    @Test
    fun foregroundServiceTypesGateMicrophoneTypeAtApi30() {
        val mp = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE

        assertEquals(mp, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = false, sdkInt = 29))
        assertEquals(mp, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = true, sdkInt = 29))
        assertEquals(mp, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = false, sdkInt = 30))
        assertEquals(mp or mic, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = true, sdkInt = 30))
        assertEquals(mp or mic, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = true, sdkInt = 34))
        assertEquals(mp, ScreenCaptureSdk.foregroundServiceTypes(includeMicrophone = false, sdkInt = 34))
    }

    @Test
    fun teardownReleasesDisplaySurfaceAudioBeforeProjectionAndIsIdempotent() {
        val events = mutableListOf<String>()
        val teardown = ScreenCaptureTeardown()

        val first = teardown.runOnce(
            releaseDisplay = { events += "display" },
            releaseSurface = { events += "surface" },
            releaseAudio = { events += "audio" },
            stopProjection = { events += "projection" },
            stopForegroundService = { events += "service" },
            notifyStopped = { events += "notify" },
        )
        assertTrue(first)
        assertEquals(listOf("display", "surface", "audio", "projection", "service", "notify"), events)

        // Second exit path (e.g., onStop followed by onDestroy) must not double-release or double-notify.
        val second = teardown.runOnce(
            releaseDisplay = { events += "display2" },
            releaseSurface = { events += "surface2" },
            releaseAudio = { events += "audio2" },
            stopProjection = { events += "projection2" },
            stopForegroundService = { events += "service2" },
            notifyStopped = { events += "notify2" },
        )
        assertFalse(second)
        assertEquals(listOf("display", "surface", "audio", "projection", "service", "notify"), events)
    }

    @Test
    fun teardownStillStopsProjectionAndServiceWhenEarlierStepThrows() {
        val events = mutableListOf<String>()
        val teardown = ScreenCaptureTeardown()

        teardown.runOnce(
            releaseDisplay = {
                events += "display"
                throw RuntimeException("display failed")
            },
            releaseSurface = { events += "surface" },
            releaseAudio = {
                events += "audio"
                throw IllegalStateException("audio record dead")
            },
            stopProjection = { events += "projection" },
            stopForegroundService = { events += "service" },
            notifyStopped = { events += "notify" },
        )

        assertEquals(listOf("display", "surface", "audio", "projection", "service", "notify"), events)
    }
}
