package com.kruxsys.klex.update

import com.kruxsys.klex.update.UpdatePolicy.CHECK_INTERVAL_MS
import com.kruxsys.klex.update.UpdatePolicy.RETRY_AFTER_FAILURE_MS
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatePolicyTest {

    private val now = 1_800_000_000_000L

    @Test
    fun neverCheckedIsDue() {
        assertTrue(UpdatePolicy.shouldAutoCheck(enabled = true, nowMs = now, lastCheckMs = 0, lastAttemptMs = 0))
    }

    @Test
    fun atMostOnceADay() {
        assertFalse(UpdatePolicy.shouldAutoCheck(true, now, now - 1000, 0))
        assertFalse(UpdatePolicy.shouldAutoCheck(true, now, now - CHECK_INTERVAL_MS + 1, 0))
        assertTrue(UpdatePolicy.shouldAutoCheck(true, now, now - CHECK_INTERVAL_MS, 0))
        assertTrue(UpdatePolicy.shouldAutoCheck(true, now, now - 3 * CHECK_INTERVAL_MS, 0))
    }

    @Test
    fun switchedOffNeverChecks() {
        assertFalse(UpdatePolicy.shouldAutoCheck(false, now, 0, 0))
    }

    @Test
    fun aClockThatWentBackIsDue() {
        assertTrue(UpdatePolicy.shouldAutoCheck(true, now, now + 5 * CHECK_INTERVAL_MS, 0))
    }

    @Test
    fun aFailedTryWaitsAnHour() {
        assertFalse(UpdatePolicy.shouldAutoCheck(true, now, 0, now - 60_000))
        assertTrue(UpdatePolicy.shouldAutoCheck(true, now, 0, now - RETRY_AFTER_FAILURE_MS))
        // The process clock going back doesn't block it either.
        assertTrue(UpdatePolicy.shouldAutoCheck(true, now, 0, now + 60_000))
    }

    @Test
    fun skipSilencesOnlyTheAutomaticCheck() {
        assertFalse(UpdatePolicy.shouldOffer(versionCode = 14, skippedCode = 14, manual = false))
        assertTrue(UpdatePolicy.shouldOffer(versionCode = 14, skippedCode = 14, manual = true))
        // A newer build than the skipped one is offered again.
        assertTrue(UpdatePolicy.shouldOffer(versionCode = 15, skippedCode = 14, manual = false))
        assertTrue(UpdatePolicy.shouldOffer(versionCode = 14, skippedCode = 0, manual = false))
    }

    @Test
    fun offersWaitForBrowsing() {
        assertTrue(UpdatePolicy.canOfferNow(playerVisible = false, inRoom = false, finishing = false))
        assertFalse(UpdatePolicy.canOfferNow(playerVisible = true, inRoom = false, finishing = false))
        assertFalse(UpdatePolicy.canOfferNow(playerVisible = false, inRoom = true, finishing = false))
        assertFalse(UpdatePolicy.canOfferNow(playerVisible = false, inRoom = false, finishing = true))
    }
}
