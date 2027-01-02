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
    fun teardownSignalsAllWorkersFirstThenWaitsWithOneSharedDeadlineBeforeProjectionStop() {
        val events = mutableListOf<String>()
        var fakeNowNs = 1_000_000_000L
        val teardown = ScreenCaptureTeardown(clockNs = { fakeNowNs })

        var surfaceBudgetMs = -1L
        var audioBudgetMs = -1L

        val first = teardown.runOnce(
            totalDeadlineMs = 250L,
            releaseDisplay = { events += "display" },
            signalSurface = { events += "signalSurface" },
            signalAudio = { events += "signalAudio" },
            awaitSurface = { remainingMs ->
                surfaceBudgetMs = remainingMs
                events += "awaitSurface"
                // Simulate GL cleanup taking 180 ms of the shared 250 ms budget.
                fakeNowNs += 180_000_000L
            },
            finishAudio = { remainingMs ->
                audioBudgetMs = remainingMs
                events += "finishAudio"
            },
            stopProjection = { events += "projection" },
            stopForegroundService = { events += "service" },
            notifyStopped = { events += "notify" },
        )

        assertTrue(first)
        assertEquals(
            listOf(
                "display",
                "signalSurface",
                "signalAudio",
                "awaitSurface",
                "finishAudio",
                "projection",
                "service",
                "notify",
            ),
            events,
        )
        assertEquals(250L, surfaceBudgetMs)
        assertEquals(70L, audioBudgetMs)

        // Second exit path (e.g., onStop followed by onDestroy) must not double-release or double-notify.
        val second = teardown.runOnce(
            releaseDisplay = { events += "display2" },
            signalSurface = { events += "signalSurface2" },
            signalAudio = { events += "signalAudio2" },
            awaitSurface = { events += "awaitSurface2" },
            finishAudio = { events += "finishAudio2" },
            stopProjection = { events += "projection2" },
            stopForegroundService = { events += "service2" },
            notifyStopped = { events += "notify2" },
        )
        assertFalse(second)
        assertEquals(8, events.size)
    }

    @Test
    fun teardownStillStopsProjectionWhenDeadlineExhaustedOrEarlierStepThrows() {
        val events = mutableListOf<String>()
        var fakeNowNs = 5_000_000_000L
        val teardown = ScreenCaptureTeardown(clockNs = { fakeNowNs })
        var audioBudgetMs = -1L

        teardown.runOnce(
            totalDeadlineMs = 200L,
            releaseDisplay = {
                events += "display"
                throw RuntimeException("display failed")
            },
            signalSurface = { events += "signalSurface" },
            signalAudio = {
                events += "signalAudio"
                throw IllegalStateException("audio record dead")
            },
            awaitSurface = {
                events += "awaitSurface"
                // Exhaust the shared deadline.
                fakeNowNs += 300_000_000L
            },
            finishAudio = { remainingMs ->
                audioBudgetMs = remainingMs
                events += "finishAudio"
            },
            stopProjection = { events += "projection" },
            stopForegroundService = { events += "service" },
            notifyStopped = { events += "notify" },
        )

        assertEquals(0L, audioBudgetMs)
        assertEquals(
            listOf(
                "display",
                "signalSurface",
                "signalAudio",
                "awaitSurface",
                "finishAudio",
                "projection",
                "service",
                "notify",
            ),
            events,
        )
    }
}
