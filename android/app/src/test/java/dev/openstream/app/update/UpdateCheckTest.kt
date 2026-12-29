package dev.openstream.app.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    @Test
    fun onlyNewerReleasesAreOffered() {
        assertTrue(UpdateCheck.isNewer("v1.7.0", "1.6.0"))
        assertTrue(UpdateCheck.isNewer("v1.10.0", "1.9.9-dev"))
        assertFalse(UpdateCheck.isNewer("v1.6.0", "1.6.0-dev"))
        assertFalse(UpdateCheck.isNewer("v1.5.9", "1.6.0"))
        for (odd in listOf("", "latest", "v2", "v2.0.0-beta1", "v9999999999.0.0")) {
            assertFalse(odd, UpdateCheck.isNewer(odd, "1.6.0"))
        }
    }
}
