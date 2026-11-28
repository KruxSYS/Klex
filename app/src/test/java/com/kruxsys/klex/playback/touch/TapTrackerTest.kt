package com.kruxsys.klex.playback.touch

import com.kruxsys.klex.playback.touch.TapAction.Restore
import com.kruxsys.klex.playback.touch.TapAction.Seek
import com.kruxsys.klex.playback.touch.TapAction.Toggle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TapTrackerTest {

    private val w = 1920f
    private val left = 200f
    private val centre = 960f
    private val right = 1700f

    /** A 60 ms tap starting at [at]. */
    private fun TapTracker.tap(at: Long, x: Float, visible: Boolean = false) = onTap(at, at + 60, x, 500f, w, visible)

    @Test
    fun zonesAreThirds() {
        assertEquals(TapZone.LEFT, TapZones.zoneOf(0f, w))
        assertEquals(TapZone.LEFT, TapZones.zoneOf(639f, w))
        assertEquals(TapZone.CENTRE, TapZones.zoneOf(640f, w))
        assertEquals(TapZone.CENTRE, TapZones.zoneOf(1279f, w))
        assertEquals(TapZone.RIGHT, TapZones.zoneOf(1280f, w))
        assertEquals(TapZone.CENTRE, TapZones.zoneOf(10f, 0f))
    }

    @Test
    fun singleTapTogglesAtOnce() {
        val t = TapTracker()
        assertEquals(listOf(Toggle), t.tap(0, centre))
        assertEquals(listOf(Toggle), t.tap(0, right))
    }

    @Test
    fun rightDoubleTapRestoresAndSeeksForward() {
        val t = TapTracker()
        assertEquals(listOf(Toggle), t.tap(0, right, visible = false))
        assertEquals(listOf(Restore(false), Seek(forward = true, count = 1)), t.tap(200, right, visible = true))
    }

    @Test
    fun leftDoubleTapRestoresShownControlsAndSeeksBack() {
        val t = TapTracker()
        assertEquals(listOf(Toggle), t.tap(0, left, visible = true))
        assertEquals(listOf(Restore(true), Seek(forward = false, count = 1)), t.tap(250, left, visible = false))
    }

    @Test
    fun thirdAndFourthTapsAccumulate() {
        val t = TapTracker()
        t.tap(0, right)
        t.tap(200, right)
        assertEquals(listOf(Seek(true, 2)), t.tap(600, right))
        assertEquals(listOf(Seek(true, 3)), t.tap(1200, right))
    }

    @Test
    fun switchingSidesResetsTheCount() {
        val t = TapTracker()
        t.tap(0, right)
        t.tap(200, right)
        t.tap(500, right)
        assertEquals(listOf(Seek(false, 1)), t.tap(900, left))
        assertEquals(listOf(Seek(false, 2)), t.tap(1300, left))
    }

    @Test
    fun centreDoubleTapIsTwoToggles() {
        val t = TapTracker()
        assertEquals(listOf(Toggle), t.tap(0, centre))
        assertEquals(listOf(Toggle), t.tap(150, centre))
        assertFalse(t.inSeekMode(300))
    }

    @Test
    fun centreTapLeavesSeekModeAndToggles() {
        val t = TapTracker()
        t.tap(0, right)
        t.tap(200, right)
        assertEquals(listOf(Toggle), t.tap(500, centre))
        assertFalse(t.inSeekMode(600))
    }

    @Test
    fun timeoutLeavesSeekMode() {
        val t = TapTracker(chainMs = 800)
        t.tap(0, right)
        t.tap(200, right) // released at 260
        assertTrue(t.inSeekMode(1000))
        assertFalse(t.inSeekMode(1100))
        // Long after: an ordinary tap again, and a fresh double-tap starts at 1.
        assertEquals(listOf(Toggle), t.tap(2000, right))
        assertEquals(listOf(Restore(false), Seek(true, 1)), t.tap(2200, right))
    }

    @Test
    fun slowSecondTapIsAnotherToggle() {
        val t = TapTracker(doubleTapTimeoutMs = 300)
        t.tap(0, right) // released at 60
        assertEquals(listOf(Toggle), t.tap(400, right))
    }

    @Test
    fun doubleTapNeedsTheSameSide() {
        val t = TapTracker()
        t.tap(0, left)
        assertEquals(listOf(Toggle), t.tap(150, right))
    }

    @Test
    fun doubleTapRespectsSlop() {
        val t = TapTracker(doubleTapSlopPx = 100f)
        t.onTap(0, 60, 1500f, 500f, w, false)
        assertEquals(listOf(Toggle), t.onTap(200, 260, 1800f, 500f, w, true))
    }

    @Test
    fun resetForgetsEverything() {
        val t = TapTracker()
        t.tap(0, right)
        t.reset()
        assertEquals(listOf(Toggle), t.tap(150, right))
    }
}
