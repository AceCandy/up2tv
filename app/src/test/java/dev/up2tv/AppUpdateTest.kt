package dev.up2tv

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class AppUpdateTest {
    @Test fun comparesNumericReleases() {
        assertTrue(newerVersion("0.10.0", "0.9.9"))
        assertTrue(newerVersion("1.0.0", "0.99.99"))
        assertTrue(newerVersion("0.2.1", "0.2.0"))
        assertFalse(newerVersion("0.2.0", "0.2.0"))
        assertFalse(newerVersion("0.1.9", "0.2.0"))
    }

    @Test fun rejectsUnexpectedTagFormats() {
        for (value in listOf("0.3", "0.3.0-rc1", "../0.3.0", "0.3.0/other")) {
            assertThrows(IllegalArgumentException::class.java) { newerVersion(value, "0.2.0") }
        }
    }

    private val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"

    @Test fun checksDownloadAndReportsCompletion() {
        val output = ByteArrayOutputStream()
        var progress = 0
        copyVerified("abc".byteInputStream(), output, 3, digest) { progress = it }
        assertEquals(100, progress)
        assertEquals("abc", output.toString("UTF-8"))
    }

    @Test fun rejectsTruncatedOversizedAndModifiedFiles() {
        for (body in listOf("ab", "abcd", "abd")) {
            assertThrows(IllegalStateException::class.java) {
                copyVerified(body.byteInputStream(), ByteArrayOutputStream(), 3, digest) {}
            }
        }
    }
}
