package com.kruxsys.klex.playback

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackErrorsTest {

    /** Every error code Media3 has. */
    private val codes = PlaybackException::class.java.fields
        .filter { it.name.startsWith("ERROR_CODE_") && it.type == Int::class.javaPrimitiveType }
        .map { it.getInt(null) }

    @Test
    fun noErrorShowsACodeName() {
        // Seen in 2.7.2: "Playback failed (ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)".
        assertTrue(codes.size > 25)
        for (code in codes) for (local in listOf(false, true)) {
            val p = PlaybackErrors.problem(code, local = local)
            val text = p.title + " " + p.detail
            assertFalse(text, text.contains("ERROR_CODE") || text.contains("_"))
            assertTrue(text, p.title.isNotBlank() && !p.title.endsWith(".") && p.detail.endsWith("."))
        }
    }

    @Test
    fun aLostConnectionIsNotBlamedOnTheDevice() {
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            val p = PlaybackErrors.problem(code)
            assertEquals(PlaybackErrors.CONNECTION_LOST, p)
            assertFalse(p.settingsHelp) // another track wouldn't help
        }
        assertEquals(PlaybackErrors.CONNECTION_LOST, PlaybackErrors.problem(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 503))
    }

    @Test
    fun badHttpStatusNamesTheStatusUnlessItHasPlainWords() {
        val bad = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertEquals("The server couldn't send the stream (HTTP 400)", PlaybackErrors.problem(bad, 400).title)
        assertEquals("The server couldn't send the stream", PlaybackErrors.problem(bad).title)
        assertEquals("The server refused the stream", PlaybackErrors.problem(bad, 403).title)
        assertEquals("The server can't find this file", PlaybackErrors.problem(bad, 404).title)
    }

    @Test
    fun settingsAreOfferedWhenAnotherTrackOrQualityMayPlay() {
        assertTrue(PlaybackErrors.problem(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED).settingsHelp)
        assertTrue(PlaybackErrors.unplayable("Not enough space on the server.").settingsHelp)
        assertFalse(PlaybackErrors.problem(PlaybackException.ERROR_CODE_DECODING_FAILED, local = true).settingsHelp)
    }
}
