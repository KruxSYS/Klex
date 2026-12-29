package com.kruxsys.klex.playback

import androidx.media3.common.PlaybackException
import com.kruxsys.klex.playback.ErrorRecovery.Action
import com.kruxsys.klex.playback.ErrorRecovery.Cause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

class ErrorRecoveryTest {

    private fun action(cause: Cause, local: Boolean = false, server: Boolean = true, direct: Boolean = false, dash: Boolean = false) =
        ErrorRecovery.action(cause, isLocal = local, serverThere = server, isDirectPlay = direct, dashCanRetry = dash)

    @Test
    fun aLostConnectionNeverGoesToTheTranscoder() {
        // 2.7.2: "Can't direct play this here, transcoding instead" after a dropped connection.
        for (code in listOf(PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED, PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT)) {
            assertEquals(Cause.NETWORK, ErrorRecovery.cause(code))
        }
        assertEquals(Action.SHOW, action(Cause.NETWORK, direct = true))
        assertEquals(Action.SHOW, action(Cause.NETWORK, dash = true))
        assertEquals(Action.SHOW, action(Cause.NETWORK))
    }

    @Test
    fun aFileTheDeviceCannotPlayStillGetsConverted() {
        for (code in listOf(
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_TIMEOUT
        )) assertEquals(Cause.MEDIA, ErrorRecovery.cause(code))
        assertEquals(Action.CONVERT, action(Cause.MEDIA, direct = true))
        assertEquals(Action.SHOW, action(Cause.MEDIA))
    }

    @Test
    fun theServerAnsweringIsNotALostConnection() {
        val bad = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        for (status in listOf(400, 403, 404, 500, null)) assertEquals("$status", Cause.SERVER, ErrorRecovery.cause(bad, status))
        for (status in 502..504) assertEquals("$status", Cause.NETWORK, ErrorRecovery.cause(bad, status))
        assertEquals(Action.CONVERT, action(Cause.SERVER, direct = true))
    }

    @Test
    fun aFailedDashStreamGoesToHlsOnce() {
        assertEquals(Action.RETRY_HLS, action(Cause.MEDIA, dash = true))
        assertEquals(Action.RETRY_HLS, action(Cause.SERVER, dash = true))
        assertEquals(Action.SHOW, action(Cause.SERVER, dash = false))
    }

    @Test
    fun aBrokenDownloadStreamsWhenItsServerIsThere() {
        for (cause in Cause.entries) {
            assertEquals(Action.STREAM_COPY, action(cause, local = true, server = true, direct = true))
            assertEquals(Action.SHOW, action(cause, local = true, server = false, direct = true))
        }
    }

    @Test
    fun onlyAnAutomaticStepHasANotice() {
        assertNull(ErrorRecovery.notice(Action.SHOW, Cause.NETWORK))
        for (a in Action.entries - Action.SHOW) assertNotNull(ErrorRecovery.notice(a, Cause.MEDIA))
        // The server's doing isn't blamed on the device.
        assertFalse(ErrorRecovery.notice(Action.CONVERT, Cause.SERVER)!!.contains("here"))
    }

    @Test
    fun retriesSlowDownButKeepComing() {
        assertEquals(listOf(0L, 1000L, 2000L, 3000L, 3000L), listOf(1, 2, 3, 4, 40).map(ErrorRecovery::retryDelayMs))
        assertEquals(0L, ErrorRecovery.retryDelayMs(0))
    }

    @Test
    fun otherExceptionsAreNotConnectionLoss() {
        assertFalse(ErrorRecovery.isConnectionLoss(IOException("disk")))
        assertFalse(ErrorRecovery.isConnectionLoss(IllegalStateException(IOException())))
    }
}
