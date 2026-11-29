package dev.openstream.app.stream

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionTargetTest {
    @Test
    fun srtCallerUrlLeavesIpv4AndHostnameUnchanged() {
        assertEquals(
            "srt://192.168.1.20:9000?mode=caller&latency=120",
            ConnectionTarget("obs", "192.168.1.20", 9000, 120).toSrtCallerUrl(),
        )
        assertEquals(
            "srt://obs.local:9000?mode=caller&latency=120",
            ConnectionTarget("obs", "obs.local", 9000, 120).toSrtCallerUrl(),
        )
    }

    @Test
    fun srtCallerUrlBracketsUnbracketedIpv6Literals() {
        assertEquals(
            "srt://[2001:db8::1]:9000?mode=caller&latency=120",
            ConnectionTarget("obs", "2001:db8::1", 9000, 120).toSrtCallerUrl(),
        )
        assertEquals(
            "srt://[::1]:9000?mode=caller&latency=120",
            ConnectionTarget("obs", "::1", 9000, 120).toSrtCallerUrl(),
        )
    }

    @Test
    fun srtCallerUrlDoesNotDoubleBracketIpv6Literals() {
        assertEquals(
            "srt://[2001:db8::1]:9000?mode=caller&latency=120",
            ConnectionTarget("obs", "[2001:db8::1]", 9000, 120).toSrtCallerUrl(),
        )
    }

    @Test
    fun srtCallerUrlEncodesPassphraseAndRedactsToString() {
        val secret = "my-secret+pass 123"
        val target = ConnectionTarget("obs", "192.168.42.10", 9100, 120, passphrase = secret, pbkeylen = 32)
        val url = target.toSrtCallerUrl()
        assertTrue(url.contains("passphrase=my-secret%2Bpass%20123"))
        assertTrue(url.contains("pbkeylen=32"))
        assertFalse(target.toString().contains(secret))
        assertTrue(target.toString().contains("encrypted=true"))

        assertThrows(IllegalArgumentException::class.java) {
            ConnectionTarget("obs", "192.168.42.10", 9100, 120, passphrase = "short").toSrtCallerUrl()
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConnectionTarget("obs", "192.168.42.10", 9100, 120, passphrase = "long-enough-secret", pbkeylen = 20).toSrtCallerUrl()
        }
    }

    @Test
    fun srtStreamClientBoundUrlCombinesUsbPinningAndSessionPassphrase() {
        val client = SrtStreamClient()
        client.requiredLocalAddress = "192.168.42.129"
        client.requiredInterfaceName = "rndis0"
        client.requiredPeerAddress = "192.168.42.10"
        client.sessionPassphrase = "a".repeat(32)
        client.sessionPbkeylen = 32
        val bound = client.boundUrl("srt://0.0.0.0:9100?mode=listener&latency=120")
        assertTrue(bound.contains("localaddr=192.168.42.129"))
        assertTrue(bound.contains("localif=rndis0"))
        assertTrue(bound.contains("peeraddr=192.168.42.10"))
        assertTrue(bound.contains("passphrase=${"a".repeat(32)}"))
        assertTrue(bound.contains("pbkeylen=32"))

        assertThrows(IllegalArgumentException::class.java) {
            client.sessionPassphrase = "too-short"
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.sessionPbkeylen = 12
        }
    }
}
