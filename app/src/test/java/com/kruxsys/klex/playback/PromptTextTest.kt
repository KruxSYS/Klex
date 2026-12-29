package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PromptTextTest {
    @Test
    fun longWaitsAreMinutesAndSeconds() {
        assertEquals("Up next in 3:57", PromptText.upNext(237))
        assertEquals("Up next in 1:00", PromptText.upNext(60))
        assertEquals("Up next in 59 s", PromptText.upNext(59))
        assertEquals("Up next in 0 s", PromptText.upNext(-3))
        assertEquals("Skipping intro in 5 s", PromptText.counting(PromptText.Skip.INTRO, 5))
        assertEquals("Next episode in 1 s", PromptText.counting(PromptText.Skip.NEXT, 1))
    }

    @Test
    fun keysAreNamedOnlyWhenTheyActOnThePrompt() {
        assertEquals("OK", PromptText.skipHint(isTouch = false, controlsUp = false, counting = false))
        assertEquals("BACK to cancel", PromptText.skipHint(isTouch = false, controlsUp = false, counting = true))
        assertNull("OK presses the focused button", PromptText.skipHint(isTouch = false, controlsUp = true, counting = false))
        assertEquals("BACK to cancel", PromptText.skipHint(isTouch = false, controlsUp = true, counting = true))
        assertEquals("BACK to cancel", PromptText.upNextHint(isTouch = false, controlsUp = true, counting = true))
        assertNull("no keys on a phone", PromptText.skipHint(isTouch = true, controlsUp = false, counting = true))
        assertNull(PromptText.upNextHint(isTouch = false, controlsUp = true, counting = false))
        assertEquals("Tap to play now", PromptText.upNextHint(isTouch = true, controlsUp = true, counting = true))
    }

    @Test
    fun theCountdownBarFillsUp() {
        assertEquals(0, PromptText.elapsed(5_000, 5_000))
        assertEquals(500, PromptText.elapsed(2_500, 5_000))
        assertEquals(1000, PromptText.elapsed(-200, 5_000))
        assertEquals(0, PromptText.elapsed(9_000, 5_000))
        assertEquals("nothing to wait for", 1000, PromptText.elapsed(0, 0))
    }
}
