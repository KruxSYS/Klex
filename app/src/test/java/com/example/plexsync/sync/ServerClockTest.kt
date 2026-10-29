package com.example.plexsync.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerClockTest {

    private var nowMs = 1_000_000L
    private val clock = ServerClock { nowMs }

    /** Ping sent at [sentAt], answered by a server whose clock is [skew] ahead, received [rtt] later. */
    private fun sample(sentAt: Long, rtt: Long, skew: Long) {
        nowMs = sentAt + rtt
        clock.addSample(sentAt, sentAt + rtt / 2 + skew)
    }

    @Test
    fun offsetAndRttFromSymmetricPath() {
        sample(sentAt = 1_000_000, rtt = 100, skew = 2_000)
        assertEquals(2_000, clock.offsetMs)
        assertEquals(100, clock.rttMs)
    }

    @Test
    fun lowRttHalfWinsOverAQueuedPacket() {
        sample(1_000_000, 40, 500)
        sample(1_001_000, 40, 500)
        sample(1_002_000, 40, 500)
        sample(1_003_000, 2_000, 1_500) // a delayed pong with a skewed estimate
        assertEquals(500, clock.offsetMs)
        assertEquals(40, clock.rttMs)
    }

    @Test
    fun pausedPositionIsNotProjected() {
        clock.lastHostClock = 5
        assertEquals(10_000, clock.projectHostPos(10_000, playing = false))
    }

    @Test
    fun projectsByAgeOnServerClock() {
        sample(1_000_000, 100, 3_000) // server 3 s ahead
        nowMs = 1_010_000
        // The server stamped the sync 400 ms ago in its own time.
        clock.lastHostClock = nowMs + 3_000 - 400
        assertEquals(20_400, clock.projectHostPos(20_000, playing = true))
    }

    @Test
    fun ageIsClampedToFiveSeconds() {
        sample(1_000_000, 100, 0)
        nowMs = 1_100_000
        clock.lastHostClock = nowMs - 60_000
        assertEquals(25_000, clock.projectHostPos(20_000, playing = true))
        clock.lastHostClock = nowMs + 60_000
        assertEquals(20_000, clock.projectHostPos(20_000, playing = true))
    }

    /** Regression: before any pong, a skewed device clock was read as the sync's age. */
    @Test
    fun beforeFirstPongUsesHalfRttNotTheUnknownOffset() {
        nowMs = 2_000_000
        clock.lastHostClock = nowMs - 4_000 // device clock 4 s ahead of the server
        assertEquals(20_000, clock.projectHostPos(20_000, playing = true))
    }

    @Test
    fun resetForgetsSamples() {
        sample(1_000_000, 100, 3_000)
        clock.reset()
        assertEquals(0, clock.offsetMs)
        assertEquals(0, clock.rttMs)
        assertEquals(0, clock.lastHostClock)
    }
}
