package com.kruxsys.klex.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StallWatchTest {

    private val watch = StallWatch()

    @Test
    fun aShortDropoutTheBufferCoversIsNeverReported() {
        watch.onFailure(1_000)
        watch.onFailure(5_000)
        assertFalse(watch.isLost(30_000)) // still playing from the buffer
        watch.onProgress()
        watch.onWaiting(31_000)
        assertFalse(watch.isLost(60_000)) // connection back: only slow
    }

    @Test
    fun reportedWithinTwelveSecondsOfThePictureStopping() {
        // Silent drop: the buffer runs dry, the first request times out 10 s later.
        watch.onWaiting(100_000)
        assertFalse(watch.isLost(109_000))
        watch.onFailure(110_000)
        assertFalse(watch.isLost(111_900))
        assertTrue(watch.isLost(112_000))
    }

    @Test
    fun soonerWhenRequestsWereFailingBeforeThePictureStopped() {
        watch.onFailure(80_000)
        watch.onWaiting(100_000)
        assertFalse(watch.isLost(103_900))
        assertTrue(watch.isLost(104_000))
    }

    @Test
    fun aSlowServerIsNotALostConnection() {
        watch.onWaiting(0)
        assertFalse(watch.isLost(120_000)) // e.g. Plex still preparing a heavy conversion
    }

    @Test
    fun playingAgainEndsTheWait() {
        watch.onWaiting(0)
        watch.onFailure(1_000)
        watch.onPlaying()
        assertFalse(watch.isLost(50_000))
        watch.onWaiting(50_000)
        watch.onProgress()
        assertFalse(watch.isLost(70_000))
    }

    @Test
    fun repeatedBufferingEventsKeepTheFirstTime() {
        watch.onWaiting(0)
        watch.onFailure(9_000)
        watch.onWaiting(8_000)
        assertTrue(watch.isLost(12_000))
        watch.reset()
        assertFalse(watch.isLost(90_000))
    }
}
