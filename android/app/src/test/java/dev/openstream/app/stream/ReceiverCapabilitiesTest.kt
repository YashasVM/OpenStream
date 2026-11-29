package dev.openstream.app.stream

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReceiverCapabilitiesTest {
    private fun receiver() = JSONObject("""{"version":1,"codecs":["video/avc","video/hevc"],"maxWidth":3840,"maxHeight":2160,"maxFps":30,"dynamicRanges":["sdr","hlg10"]}""")
    @Test fun legacyCannotAuthorizeHighModes() {
        assertTrue(ReceiverCapabilities.accepts(null, StreamConfig.Default1080p30))
        for (quality in listOf(VideoQuality.Usb4k, VideoQuality.UsbHdr, VideoQuality.Usb4kHdr)) {
            val config = StreamConfig.forQuality(quality)
            assertEquals(30, config.fps)
            assertTrue(config.requiresUsb)
            assertFalse(ReceiverCapabilities.accepts(null, config))
            assertTrue(ReceiverCapabilities.accepts(receiver(), config))
        }
    }
    @Test fun rejectsMissingHdrAndInsufficientDimensions() {
        val hdr = StreamConfig.forQuality(VideoQuality.Usb4kHdr)
        assertFalse(ReceiverCapabilities.accepts(receiver().put("dynamicRanges", org.json.JSONArray("[\"sdr\"]")), hdr))
        assertFalse(ReceiverCapabilities.accepts(receiver().put("maxWidth", 1920), hdr))
        assertFalse(ReceiverCapabilities.accepts(receiver().put("maxFps", "30"), hdr))
        assertFalse(ReceiverCapabilities.accepts(receiver().put("version", 2), hdr))
        assertEquals("hlg10", ReceiverCapabilities.session(hdr).getString("dynamicRange"))
        assertEquals("video/hevc", ReceiverCapabilities.session(hdr).getString("codec"))
    }

    @Test fun negotiatesPerSessionSrtEncryptionAndFallsBackForLegacyPeers() {
        val modern = receiver().put("srtEncryption", true).put("srtKeyLengths", org.json.JSONArray("[16,24,32]"))
        assertTrue(ReceiverCapabilities.supportsSrtEncryption(modern))
        assertEquals(32, ReceiverCapabilities.preferredSrtKeyLength(modern))
        assertFalse(ReceiverCapabilities.supportsSrtEncryption(receiver()))
        assertFalse(ReceiverCapabilities.supportsSrtEncryption(null))

        val aes128Only = receiver().put("srtEncryption", true).put("srtKeyLengths", org.json.JSONArray("[16]"))
        assertEquals(16, ReceiverCapabilities.preferredSrtKeyLength(aes128Only))

        val key1 = ReceiverCapabilities.generateSessionPassphrase()
        val key2 = ReceiverCapabilities.generateSessionPassphrase()
        assertEquals(64, key1.length)
        assertTrue(key1.matches(Regex("[0-9a-f]{64}")))
        assertNotEquals(key1, key2)

        val encryptedSession = ReceiverCapabilities.session(StreamConfig.forQuality(VideoQuality.Usb4kHdr), key1, 32)
        assertTrue(encryptedSession.getBoolean("srtEncryption"))
        assertEquals(key1, encryptedSession.getString("srtPassphrase"))
        assertEquals(32, encryptedSession.getInt("srtPbkeylen"))
        assertEquals(3840, encryptedSession.getInt("width"))
        assertEquals(2160, encryptedSession.getInt("height"))
        assertEquals("hlg10", encryptedSession.getString("dynamicRange"))

        val legacySession = ReceiverCapabilities.session(StreamConfig.Default1080p30)
        assertFalse(legacySession.has("srtPassphrase"))
        assertFalse(legacySession.has("srtEncryption"))
    }
}
