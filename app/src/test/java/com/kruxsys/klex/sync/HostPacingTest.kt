package com.kruxsys.klex.sync

import com.kruxsys.klex.sync.HostPacing.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class HostPacingTest {

    private fun client(posMs: Long, bufferedMs: Long = posMs + 30_000, state: String = "playing") =
        PeerRow(id = "c$posMs", name = "TV", role = "client", posMs = posMs, bufferedMs = bufferedMs,
            playbackState = state, playing = state == "playing")

    @Test
    fun pausesWhenWorstClientFarBehindAndBuffering() {
        val c = client(posMs = 50_000, state = "buffering")
        assertEquals(Action.PAUSE, HostPacing.decide(true, false, 60_000, listOf(c)))
    }

    @Test
    fun pausesWhenFarBehindAndUnderBuffered() {
        val c = client(posMs = 50_000, bufferedMs = 52_000)
        assertEquals(Action.PAUSE, HostPacing.decide(true, false, 60_000, listOf(c)))
    }

    @Test
    fun doesNotPauseForHealthyClientOrSmallLead() {
        assertEquals(Action.NONE, HostPacing.decide(true, false, 60_000, listOf(client(50_000))))
        assertEquals(Action.NONE, HostPacing.decide(true, false, 60_000, listOf(client(53_000, state = "buffering"))))
    }

    @Test
    fun resumesOnceLeadUnderThreeSeconds() {
        assertEquals(Action.NONE, HostPacing.decide(false, true, 60_000, listOf(client(56_000))))
        assertEquals(Action.RESUME, HostPacing.decide(false, true, 60_000, listOf(client(57_500))))
    }

    @Test
    fun doesNotResumeWhileAnyClientBuffers() {
        val list = listOf(client(59_000), client(59_500, state = "buffering"))
        assertEquals(Action.NONE, HostPacing.decide(false, true, 60_000, list))
    }

    /** Regression: the last viewer leaving mid catch-up left the host paused for good. */
    @Test
    fun resumesWhenRosterEmptiesDuringCatchup() {
        assertEquals(Action.RESUME, HostPacing.decide(false, true, 60_000, emptyList()))
    }

    /** One that never reports (or not yet) is at 0:00 on the roster. */
    @Test
    fun doesNotWaitForAViewerThatHasNotReported() {
        val silent = client(posMs = 0, bufferedMs = 0, state = "unknown")
        assertEquals(Action.NONE, HostPacing.decide(true, false, 600_000, listOf(silent, client(599_500))))
        assertEquals(Action.RESUME, HostPacing.decide(false, true, 600_000, listOf(silent, client(599_500))))
    }

    @Test
    fun idleHostDoesNothing() {
        assertEquals(Action.NONE, HostPacing.decide(false, false, 60_000, listOf(client(0, state = "buffering"))))
        assertEquals(Action.NONE, HostPacing.decide(true, false, 60_000, emptyList()))
    }
}
