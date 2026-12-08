package dev.seeksoul

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.seeksoul.data.PasswordCipher
import dev.seeksoul.data.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DataTest {
    @Test fun passwordRoundTrip() {
        val a = PasswordCipher.encrypt("s3cret-ü")
        val b = PasswordCipher.encrypt("s3cret-ü")
        assertNotEquals("fresh IV every time", a, b)
        assertFalse(a.contains("s3cret"))
        assertEquals("s3cret-ü", PasswordCipher.decrypt(a))
        assertEquals("s3cret-ü", PasswordCipher.decrypt(b))
        assertEquals("", PasswordCipher.encrypt(""))
    }

    @Test fun garbageDoesNotDecrypt() {
        assertNull(PasswordCipher.decrypt("AQwAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"))
        assertNull(PasswordCipher.decrypt("not base64 !!"))
    }

    @Test fun parsesRelease() {
        val r = UpdateChecker.parse(
            """{"tag_name":"v0.7.0","name":"SeekSoul 0.7.0","body":"notes","html_url":"https://github.com/o/r/releases/tag/v0.7.0",
               "assets":[{"name":"checksums.txt","browser_download_url":"https://x/c"},
                         {"name":"seeksoul-0.7.0.apk","size":123,"browser_download_url":"https://github.com/o/r/releases/download/v0.7.0/seeksoul-0.7.0.apk"}]}""",
        )
        assertEquals("0.7.0", r.version)
        assertEquals("SeekSoul 0.7.0", r.title)
        assertEquals(123L, r.apkSize)
        assertTrue(r.apkUrl!!.endsWith(".apk"))
    }

    @Test fun comparesVersions() {
        assertTrue(UpdateChecker.isNewer("0.10.0", "0.9.9"))
        assertTrue(UpdateChecker.isNewer("1.0", "0.9.9"))
        assertFalse(UpdateChecker.isNewer("0.6.0", "0.6.0"))
        assertFalse(UpdateChecker.isNewer("0.6.0-beta", "0.6.0"))
        assertFalse(UpdateChecker.isNewer("0.5.9", "0.6.0"))
    }
}
