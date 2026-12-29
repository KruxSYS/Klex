package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndOfItemTest {
    @Test
    fun aMovieOrLastEpisodeClosesThePlayer() =
        assertEquals(EndOfItem.CLOSE, EndOfItem.decide(followsHost = false, inFront = true, mayPlayNext = false))

    @Test
    fun anEpisodeGoesOnToTheNext() {
        assertEquals(EndOfItem.NEXT_EPISODE, EndOfItem.decide(followsHost = false, inFront = true, mayPlayNext = true))
        assertEquals(EndOfItem.NEXT_EPISODE, EndOfItem.decide(followsHost = false, inFront = false, mayPlayNext = true))
    }

    @Test
    fun aViewerInARoomWaitsForTheHost() {
        assertEquals(EndOfItem.STAY, EndOfItem.decide(followsHost = true, inFront = true, mayPlayNext = true))
        assertEquals(EndOfItem.STAY, EndOfItem.decide(followsHost = true, inFront = true, mayPlayNext = false))
    }

    /** Closing would leave the browse screens in the small window. */
    @Test
    fun aSmallWindowKeepsTheLastPicture() =
        assertEquals(EndOfItem.STAY, EndOfItem.decide(followsHost = false, inFront = false, mayPlayNext = false))
}

class SpinnerTimingTest {
    private val t = SpinnerTiming()

    @Test
    fun aBriefStallShowsNothing() {
        assertEquals(500L, t.update(waiting = true, nowMs = 1_000))
        assertEquals(100L, t.update(waiting = true, nowMs = 1_400))
        assertFalse(t.isVisible)
        assertNull(t.update(waiting = false, nowMs = 1_450))
        assertFalse(t.isVisible)
    }

    @Test
    fun aLongerOneShowsUntilItPlays() {
        t.update(true, 1_000)
        assertNull(t.update(true, 1_500))
        assertTrue(t.isVisible)
        assertNull(t.update(false, 4_000))
        assertFalse(t.isVisible)
    }

    @Test
    fun itNeverFlashes() {
        t.update(true, 1_000)
        t.update(true, 1_500)
        assertEquals(450L, t.update(false, 1_550))
        assertTrue(t.isVisible)
        assertNull(t.update(false, 2_000))
        assertFalse(t.isVisible)
    }

    /** Stalling again during that last half second keeps it up instead of starting over. */
    @Test
    fun aSecondStallKeepsItUp() {
        t.update(true, 1_000)
        t.update(true, 1_500)
        t.update(false, 1_600)
        assertNull(t.update(true, 1_700))
        assertTrue(t.isVisible)
        t.reset()
        assertFalse(t.isVisible)
    }
}
