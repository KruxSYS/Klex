package com.example.plexsync.sync

import com.example.plexsync.sync.DriftPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DriftPolicyTest {

    private val now = 100_000L
    private val longAgo = 0L

    @Test
    fun smallDriftHolds() {
        assertEquals(Decision.Hold, DriftPolicy.decide(10_200, 10_000, true, now, longAgo))
        assertEquals(Decision.Hold, DriftPolicy.decide(9_801, 10_000, true, now, longAgo))
    }

    @Test
    fun driftFromNudgeThresholdChangesRate() {
        val ahead = DriftPolicy.decide(10_300, 10_000, true, now, longAgo) as Decision.Rate
        assertEquals(1f + 0.08f * 300 / 1200, ahead.speed, 1e-4f)
        val behind = DriftPolicy.decide(9_400, 10_000, true, now, longAgo) as Decision.Rate
        assertEquals(1f - 0.08f * 600 / 1200, behind.speed, 1e-4f)
    }

    @Test
    fun noRateNudgeWhilePaused() {
        assertEquals(Decision.Hold, DriftPolicy.decide(10_800, 10_000, false, now, longAgo))
    }

    @Test
    fun largeDriftSeeksToTarget() {
        assertEquals(Decision.Seek(11_200), DriftPolicy.decide(11_200, 10_000, true, now, longAgo))
        assertEquals(Decision.Seek(5_000), DriftPolicy.decide(5_000, 10_000, false, now, longAgo))
    }

    @Test
    fun seekCooldownFallsBackToFullRateNudge() {
        val d = DriftPolicy.decide(13_000, 10_000, true, now, lastSeekAtMs = now - 1_000)
        assertTrue(d is Decision.Rate)
        assertEquals(1.08f, (d as Decision.Rate).speed, 1e-4f)
        // Just past the 1.5 s cooldown a seek is allowed again.
        assertEquals(Decision.Seek(13_000), DriftPolicy.decide(13_000, 10_000, true, now, now - 1_501))
    }
}
