package io.github.peacockmythos.community

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {

    @Test
    fun `versions compare semver-ish`() {
        assertTrue(UpdateCheck.isNewer("0.1.35", "0.1.34"))
        assertFalse(UpdateCheck.isNewer("0.1.34", "0.1.34"))
        assertFalse(UpdateCheck.isNewer("0.1.33", "0.1.34"))
        assertTrue(UpdateCheck.isNewer("0.1.10", "0.1.9"))
        assertTrue(UpdateCheck.isNewer("0.2", "0.1.99"))
        assertTrue(UpdateCheck.isNewer("1.0.0", "0.9.9"))
        // The tag's v and a missing patch are no difference.
        assertFalse(UpdateCheck.isNewer("v0.1.34", "0.1.34"))
        assertFalse(UpdateCheck.isNewer("0.1.34.0", "0.1.34"))
        // A pre-release sits below the release it precedes.
        assertTrue(UpdateCheck.isNewer("0.1.35", "0.1.35-rc1"))
        assertFalse(UpdateCheck.isNewer("0.1.35-rc1", "0.1.35"))
        assertTrue(UpdateCheck.isNewer("0.1.35-rc1", "0.1.34"))
    }

    @Test
    fun `the one update channel metadata gives its version`() {
        assertEquals("1.0.519", UpdateCheck.parseUpdateMeta(
            """{"version_code":1519,"version_name":"1.0.519","sha256":"abc"}"""))
        assertEquals("1.0.1519", UpdateCheck.parseUpdateMeta(
            """{"version_code":1519}"""))
        assertNull(UpdateCheck.parseUpdateMeta("""{"version_code":0,"version_name":""}"""))
        assertNull(UpdateCheck.parseUpdateMeta("<html>"))
        assertNull(UpdateCheck.parseUpdateMeta(""))
    }

    @Test
    fun `tags are normalised`() {
        assertEquals("0.1.35", UpdateCheck.normalize(" v0.1.35\n"))
        assertEquals("0.1.35", UpdateCheck.normalize("V0.1.35"))
        assertEquals("0.1.35", UpdateCheck.normalize("0.1.35"))
    }
}
