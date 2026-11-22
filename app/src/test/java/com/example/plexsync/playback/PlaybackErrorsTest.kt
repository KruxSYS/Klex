package com.example.plexsync.playback

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackErrorsTest {

    @Test
    fun badHttpStatusNamesTheStatus() {
        // The start.m3u8 400 seen on the SHIELD before the decision check.
        assertEquals("The server refused the stream (HTTP 400)", PlaybackErrors.describe(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS, 400))
        assertEquals("The server refused the stream", PlaybackErrors.describe(PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS))
    }

    @Test
    fun commonCodesArePlain() {
        assertEquals("Lost the connection to the server", PlaybackErrors.describe(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT))
        assertEquals("This device can't decode this video or audio", PlaybackErrors.describe(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
    }

    @Test
    fun unknownCodeKeepsItsName() {
        val text = PlaybackErrors.describe(PlaybackException.ERROR_CODE_DRM_UNSPECIFIED)
        assertTrue(text, text.startsWith("Playback failed (ERROR_CODE_DRM"))
    }

    @Test
    fun messageSaysWhatToDo() {
        assertEquals(
            "Lost the connection to the server. Try another track, or Stop.",
            PlaybackErrors.message(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        )
    }
}
