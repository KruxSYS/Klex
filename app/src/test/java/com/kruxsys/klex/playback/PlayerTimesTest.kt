package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerTimesTest {
    @Test
    fun remainingAddsUpWithTheElapsedTime() {
        // 20:10 of two hours; halfway through a second both still show the same one.
        assertEquals("-1:39:50", PlayerTimes.remaining(1_210_000L, 7_200_000L))
        assertEquals("-1:39:50", PlayerTimes.remaining(1_210_900L, 7_200_000L))
        assertEquals("-1:39:49", PlayerTimes.remaining(1_211_000L, 7_200_400L))
    }

    @Test
    fun nothingWithoutALengthAndNeverBelowZero() {
        assertEquals("", PlayerTimes.remaining(5_000L, 0L))
        assertEquals("", PlayerTimes.remaining(5_000L, -1L))
        assertEquals("-0:00", PlayerTimes.remaining(65_000L, 60_000L))
    }
}
