package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrubSpeedTest {
    private val film = 2 * 60 * 60_000L

    /** What a key held for [holdMs] moves, on a remote that repeats every [every] ms. */
    private fun held(holdMs: Long, every: Long, duration: Long): Long {
        var moved = ScrubSpeed.pressMs(duration)
        var at = 400L
        var last = 0L
        while (at <= holdMs) {
            moved += ScrubSpeed.holdMs(at, at - last, duration)
            last = at
            at += every
        }
        return moved
    }

    @Test
    fun aPressIsASmallStep() {
        assertEquals(10_000L, ScrubSpeed.pressMs(film))
        assertEquals(10_000L, ScrubSpeed.pressMs(5 * 60_000L))
        assertEquals(4_000L, ScrubSpeed.pressMs(120_000L))
        assertEquals(1_000L, ScrubSpeed.pressMs(20_000L))
        assertEquals(1_000L, ScrubSpeed.pressMs(0L))
    }

    @Test
    fun holdingCrossesAFilmInAboutTwelveSeconds() {
        assertTrue(held(5_000, 50, film) < film / 4)
        assertTrue(held(13_000, 50, film) >= film)
    }

    @Test
    fun aShortHoldStaysClose() = assertTrue(held(1_000, 50, film) < 60_000L)

    /** Remotes repeat at different rates; the bar moves at the same speed. */
    @Test
    fun theRepeatRateDoesNotMatter() {
        val fast = held(6_000, 33, film)
        val slow = held(6_000, 110, film)
        assertTrue("$fast / $slow", kotlin.math.abs(fast - slow) < fast / 20)
    }

    @Test
    fun aShortVideoIsNotCrossedInABlink() = assertTrue(held(4_000, 50, 300_000L) < 300_000L * 3 / 4)

    @Test
    fun aHiccupIsNotAJump() =
        assertEquals(ScrubSpeed.holdMs(6_000, 200, film), ScrubSpeed.holdMs(6_000, 3_000, film))
}
