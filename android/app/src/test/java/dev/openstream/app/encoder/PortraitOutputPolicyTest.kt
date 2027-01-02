package dev.openstream.app.encoder

import dev.openstream.app.SafeZone
import dev.openstream.app.camera.OrientationLock
import dev.openstream.app.stream.AdaptiveBitrateController
import dev.openstream.app.stream.ReceiverCapabilities
import dev.openstream.app.stream.SrtTelemetry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitOutputPolicyTest {
    @Test
    fun autoZeroAndHalfKeepLandscapeOutputUnchanged() {
        for (lock in listOf(OrientationLock.Auto, OrientationLock.Zero, OrientationLock.Half)) {
            assertFalse(lock.wantsNativePortrait)
            val decision = resolvePortraitOutput(
                captureWidth = 1920,
                captureHeight = 1080,
                fps = 30,
                bitrate = 12_000_000,
                orientation = lock,
                screenCaptureActive = false,
                micOnlyMode = false,
                hdr = false,
                transformsAvailable = true,
                receiverSupportsPortrait = true,
                supportsEncodedSize = { _, _, _, _ -> true },
            )
            assertEquals(1920, decision.encodeWidth)
            assertEquals(1080, decision.encodeHeight)
            assertFalse(decision.nativePortrait)
            assertNull(decision.fallbackReason)
        }
    }

    @Test
    fun locked90And270SelectSwappedPortraitDimensionsWhenSupported() {
        for (lock in listOf(OrientationLock.Right, OrientationLock.Left)) {
            assertTrue(lock.wantsNativePortrait)
            var probed: List<Int>? = null
            val decision = resolvePortraitOutput(
                captureWidth = 1920,
                captureHeight = 1080,
                fps = 60,
                bitrate = 25_000_000,
                orientation = lock,
                screenCaptureActive = false,
                micOnlyMode = false,
                hdr = false,
                transformsAvailable = true,
                receiverSupportsPortrait = true,
                supportsEncodedSize = { w, h, f, b ->
                    probed = listOf(w, h, f, b)
                    true
                },
            )
            assertEquals(listOf(1080, 1920, 60, 25_000_000), probed)
            assertEquals(1080, decision.encodeWidth)
            assertEquals(1920, decision.encodeHeight)
            assertTrue(decision.nativePortrait)
            assertNull(decision.fallbackReason)
        }
    }

    @Test
    fun screenShareAndMicOnlyStayLandscape() {
        val screenShare = resolvePortraitOutput(
            captureWidth = 1920,
            captureHeight = 1080,
            fps = 30,
            bitrate = 12_000_000,
            orientation = OrientationLock.Right,
            screenCaptureActive = true,
            micOnlyMode = false,
            hdr = false,
            transformsAvailable = true,
            supportsEncodedSize = { _, _, _, _ -> true },
        )
        assertEquals(1920 to 1080, screenShare.encodeWidth to screenShare.encodeHeight)
        assertFalse(screenShare.nativePortrait)
        assertNull(screenShare.fallbackReason)

        val micOnly = resolvePortraitOutput(
            captureWidth = 1920,
            captureHeight = 1080,
            fps = 30,
            bitrate = 12_000_000,
            orientation = OrientationLock.Left,
            screenCaptureActive = false,
            micOnlyMode = true,
            hdr = false,
            transformsAvailable = true,
            supportsEncodedSize = { _, _, _, _ -> true },
        )
        assertEquals(1920 to 1080, micOnly.encodeWidth to micOnly.encodeHeight)
        assertFalse(micOnly.nativePortrait)
        assertNull(micOnly.fallbackReason)
    }

    @Test
    fun unsupportedPortrait4kOr60FpsFallsBackToLetterboxedWithMessage() {
        val fallback4k = resolvePortraitOutput(
            captureWidth = 3840,
            captureHeight = 2160,
            fps = 30,
            bitrate = 35_000_000,
            orientation = OrientationLock.Right,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = false,
            transformsAvailable = true,
            receiverSupportsPortrait = true,
            supportsEncodedSize = { w, h, _, _ -> !(w == 2160 && h == 3840) },
        )
        assertEquals(3840 to 2160, fallback4k.encodeWidth to fallback4k.encodeHeight)
        assertFalse(fallback4k.nativePortrait)
        assertNotNull(fallback4k.fallbackReason)
        assertTrue(fallback4k.fallbackReason!!.contains("2160×3840@30fps"))

        val fallback60 = resolvePortraitOutput(
            captureWidth = 1920,
            captureHeight = 1080,
            fps = 60,
            bitrate = 25_000_000,
            orientation = OrientationLock.Left,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = false,
            transformsAvailable = true,
            receiverSupportsPortrait = true,
            supportsEncodedSize = { _, _, f, _ -> f <= 30 },
        )
        assertEquals(1920 to 1080, fallback60.encodeWidth to fallback60.encodeHeight)
        assertFalse(fallback60.nativePortrait)
        assertTrue(fallback60.fallbackReason!!.contains("1080×1920@60fps"))
    }

    @Test
    fun hdrProfilesCheckVideoCapabilitiesAndFallBackSafely() {
        var hdrProbed = false
        val unsupportedHdr = resolvePortraitOutput(
            captureWidth = 3840,
            captureHeight = 2160,
            fps = 30,
            bitrate = 40_000_000,
            orientation = OrientationLock.Right,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = true,
            transformsAvailable = false,
            receiverSupportsPortrait = true,
            supportsEncodedSize = { w, h, f, b ->
                hdrProbed = (w == 2160 && h == 3840 && f == 30 && b == 40_000_000)
                false
            },
        )
        assertTrue(hdrProbed)
        assertEquals(3840 to 2160, unsupportedHdr.encodeWidth to unsupportedHdr.encodeHeight)
        assertFalse(unsupportedHdr.nativePortrait)
        assertTrue(unsupportedHdr.fallbackReason!!.contains("HDR"))

        val directHdr = resolvePortraitOutput(
            captureWidth = 1920,
            captureHeight = 1080,
            fps = 30,
            bitrate = 20_000_000,
            orientation = OrientationLock.Left,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = true,
            transformsAvailable = false,
            receiverSupportsPortrait = true,
            supportsEncodedSize = { _, _, _, _ -> true },
        )
        assertEquals(1920 to 1080, directHdr.encodeWidth to directHdr.encodeHeight)
        assertFalse(directHdr.nativePortrait)
        assertTrue(directHdr.fallbackReason!!.contains("direct HDR"))
    }

    @Test
    fun legacyReceiverCompatibilityGatesPortrait4kButAllows1080pSdr() {
        val legacyCaps = JSONObject()
            .put("version", 1)
            .put("codecs", JSONArray(listOf("video/avc")))
            .put("dynamicRanges", JSONArray(listOf("sdr")))
            .put("maxWidth", 3840)
            .put("maxHeight", 2160)
            .put("maxFps", 30)
        assertFalse(ReceiverCapabilities.supportsPortrait(legacyCaps))
        assertFalse(ReceiverCapabilities.supportsPortrait(null))

        val modernCaps = JSONObject(legacyCaps.toString()).put("nativePortrait", true)
        assertTrue(ReceiverCapabilities.supportsPortrait(modernCaps))

        val legacy4k = resolvePortraitOutput(
            captureWidth = 3840,
            captureHeight = 2160,
            fps = 30,
            bitrate = 35_000_000,
            orientation = OrientationLock.Right,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = false,
            transformsAvailable = true,
            receiverSupportsPortrait = false,
            supportsEncodedSize = { _, _, _, _ -> true },
        )
        assertEquals(3840 to 2160, legacy4k.encodeWidth to legacy4k.encodeHeight)
        assertFalse(legacy4k.nativePortrait)
        assertNotNull(legacy4k.fallbackReason)

        val legacy1080 = resolvePortraitOutput(
            captureWidth = 1920,
            captureHeight = 1080,
            fps = 30,
            bitrate = 12_000_000,
            orientation = OrientationLock.Right,
            screenCaptureActive = false,
            micOnlyMode = false,
            hdr = false,
            transformsAvailable = true,
            receiverSupportsPortrait = false,
            supportsEncodedSize = { _, _, _, _ -> true },
        )
        assertEquals(1080 to 1920, legacy1080.encodeWidth to legacy1080.encodeHeight)
        assertTrue(legacy1080.nativePortrait)
    }

    @Test
    fun abrResolutionScalingPreservesPortraitAspect() {
        val candidates = portraitAwareResolutionCandidates(1080, 1920)
        assertEquals(
            listOf(1080 to 1920, 720 to 1280, 480 to 848, 360 to 640),
            candidates,
        )
        assertEquals(
            listOf(1920 to 1080, 1280 to 720, 848 to 480, 640 to 360),
            portraitAwareResolutionCandidates(1920, 1080),
        )

        val abr = AdaptiveBitrateController(
            maxBitrate = 8_000_000,
            initialBitrate = 1_500_000,
            baseFps = 30,
            baseWidth = 1080,
            baseHeight = 1920,
            supportedResolutions = candidates,
        )
        assertEquals(1080 to 1920, abr.currentResolution)

        var nowMs = 1_000L
        var sent = 100L
        var stepped: Pair<Int, Int>? = null
        for (i in 0..12) {
            nowMs += 300L
            sent += 40L
            val decision = abr.evaluate(
                SrtTelemetry(
                    sessionGeneration = 1L,
                    sentPackets = sent,
                    lostPackets = 0L,
                    retransmittedPackets = 0L,
                    rttMs = 10.0,
                    sendBufferMs = 10.0,
                    queuedBytes = 0L,
                    sendBufferPackets = 0,
                ),
                nowMs,
            )
            if (decision.targetResolution != null) {
                stepped = decision.targetResolution
                break
            }
        }
        assertEquals(720 to 1280, stepped)
    }

    @Test
    fun safeZoneBoundsMapCorrectlyInPortraitFrame() {
        val portrait = SafeZone.PORTRAIT.bounds(1080f, 1920f)!!
        assertEquals(0f, portrait.left, 0.01f)
        assertEquals(0f, portrait.top, 0.01f)
        assertEquals(1080f, portrait.right, 0.01f)
        assertEquals(1920f, portrait.bottom, 0.01f)

        val square = SafeZone.SQUARE.bounds(1080f, 1920f)!!
        assertEquals(0f, square.left, 0.01f)
        assertEquals(420f, square.top, 0.01f)
        assertEquals(1080f, square.right, 0.01f)
        assertEquals(1500f, square.bottom, 0.01f)

        val landscape = SafeZone.LANDSCAPE.bounds(1080f, 1920f)!!
        assertEquals(0f, landscape.left, 0.01f)
        assertEquals(1080f, landscape.right, 0.01f)
        assertEquals(607.5f, landscape.bottom - landscape.top, 0.01f)
    }
}
