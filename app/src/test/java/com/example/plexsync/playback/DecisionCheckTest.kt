package com.example.plexsync.playback

import com.example.plexsync.playback.DecisionCheck.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DecisionCheckTest {

    // The reply seen on the SHIELD for a Dolby Vision 5 episode with HDR off.
    private val dv5Text = "File is unplayable. DoVi (Profile 5) color space is not supported."

    @Test
    fun dv5WithHdrOffFallsBackToDirectPlayWhenOnlyHdrBlocked() {
        assertEquals(Outcome.DirectPlayInstead, DecisionCheck.outcome(200, 2000, 2003, dv5Text, directIfHdrAllowed = true))
    }

    @Test
    fun dv5WithOtherBlockersFailsWithPlexReason() {
        val out = DecisionCheck.outcome(200, 2000, 2003, dv5Text, directIfHdrAllowed = false)
        assertEquals(Outcome.Fail("Plex can't play this: DoVi (Profile 5) color space is not supported"), out)
    }

    @Test
    fun conversionOkStarts() {
        // 1001: direct play not available, conversion OK.
        assertEquals(Outcome.Transcode, DecisionCheck.outcome(200, 1001, 1001, null, directIfHdrAllowed = true))
        assertEquals(Outcome.Transcode, DecisionCheck.outcome(200, 1000, null, null, directIfHdrAllowed = false))
    }

    @Test
    fun missingCodesOrHttpFailureStillStart() {
        assertEquals(Outcome.Transcode, DecisionCheck.outcome(200, null, null, null, directIfHdrAllowed = false))
        assertEquals(Outcome.Transcode, DecisionCheck.outcome(-1, null, null, null, directIfHdrAllowed = false))
        assertFalse(DecisionCheck.cannotConvert(500, 2000, 2003))
    }

    @Test
    fun eitherCodeSaysNo() {
        assertTrue(DecisionCheck.cannotConvert(200, 2000, null))
        assertTrue(DecisionCheck.cannotConvert(200, 1001, 3000))
        assertFalse(DecisionCheck.cannotConvert(200, 1999, 1001))
    }

    @Test
    fun reasonWithoutText() {
        assertEquals("Plex can't convert this title for this device", DecisionCheck.reason(null))
        assertEquals("Plex can't convert this title for this device", DecisionCheck.reason("  File is unplayable. "))
    }
}
