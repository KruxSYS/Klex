package com.kruxsys.klex.playback.touch

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SeekLabelsTest {

    /**
     * SkipBarOverlay.deltaLabel as it was before the move to SeekLabels (2.2.0), copied verbatim: the TV
     * skip bar's text must stay byte-for-byte the same.
     */
    private fun legacyDeltaLabel(ms: Long): String {
        val sign = if (ms < 0L) "−" else "+"
        val seconds = abs(ms) / 1000L
        return if (seconds >= 60L) "%s%d:%02d".format(sign, seconds / 60L, seconds % 60L) else "$sign$seconds s"
    }

    @Test
    fun identicalToTheOldSkipBarLabel() {
        val values = listOf(
            0L, 999L, 1_000L, 10_000L, 30_000L, 59_999L, 60_000L, 90_000L, 600_000L, 3_599_000L, 3_600_000L,
            7_265_000L, -1L, -10_000L, -30_000L, -60_000L, -90_000L, -3_600_000L, 123_456L, -123_456L
        )
        for (v in values) assertEquals("ms=$v", legacyDeltaLabel(v), SeekLabels.delta(v))
    }

    @Test
    fun knownStrings() {
        assertEquals("+10 s", SeekLabels.delta(10_000))
        assertEquals("+30 s", SeekLabels.delta(30_000))
        assertEquals("+1:30", SeekLabels.delta(90_000))
        assertEquals("+60:00", SeekLabels.delta(3_600_000))
        assertEquals("−10 s", SeekLabels.delta(-10_000))
        assertEquals("−1:30", SeekLabels.delta(-90_000))
    }

    @Test
    fun accumulatedCountsTaps() {
        assertEquals("+30 s", SeekLabels.accumulated(1, 30, forward = true))
        assertEquals("+1:00", SeekLabels.accumulated(2, 30, forward = true))
        assertEquals("+1:30", SeekLabels.accumulated(3, 30, forward = true))
        assertEquals("−20 s", SeekLabels.accumulated(2, 10, forward = false))
    }
}

class ControlsAutoHideTest {

    @Test
    fun touchUnsetIsThreeSeconds() = assertEquals(3000L, ControlsAutoHide.timeoutMs(isTouch = true, storedSec = null))

    @Test
    fun touchWithFiveChosenIsFiveSeconds() = assertEquals(5000L, ControlsAutoHide.timeoutMs(isTouch = true, storedSec = 5))

    @Test
    fun tvUnsetIsFiveSeconds() = assertEquals(5000L, ControlsAutoHide.timeoutMs(isTouch = false, storedSec = null))

    @Test
    fun explicitChoiceWinsEverywhere() {
        assertEquals(8000L, ControlsAutoHide.timeoutMs(isTouch = false, storedSec = 8))
        assertEquals(15000L, ControlsAutoHide.timeoutMs(isTouch = true, storedSec = 15))
        assertEquals(3000L, ControlsAutoHide.timeoutMs(isTouch = false, storedSec = 3))
    }

    private fun hold(
        playWhenReady: Boolean = true,
        state: PlayState = PlayState.READY,
        readyOnce: Boolean = true,
        errorHold: Boolean = false,
        panelOpen: Boolean = false,
        scrubbing: Boolean = false
    ) = ControlsAutoHide.shouldHold(playWhenReady, state, readyOnce, errorHold, panelOpen, scrubbing)

    @Test
    fun playingNormallyHides() = assertFalse(hold())

    @Test
    fun pausedHolds() = assertTrue(hold(playWhenReady = false))

    @Test
    fun bufferingAtStartHolds() = assertTrue(hold(state = PlayState.BUFFERING, readyOnce = false))

    @Test
    fun rebufferingMidPlayHides() = assertFalse(hold(state = PlayState.BUFFERING, readyOnce = true))

    @Test
    fun idleAndEndedHold() {
        assertTrue(hold(state = PlayState.IDLE))
        assertTrue(hold(state = PlayState.ENDED))
    }

    @Test
    fun errorHolds() = assertTrue(hold(errorHold = true))

    @Test
    fun panelHolds() = assertTrue(hold(panelOpen = true))

    @Test
    fun scrubbingHolds() = assertTrue(hold(scrubbing = true))
}

class SwipeScrubTest {

    @Test
    fun axisWaitsForSlop() {
        assertEquals(DragAxis.UNDECIDED, SwipeScrub.axis(10f, 5f, 24f))
    }

    @Test
    fun mostlySidewaysIsHorizontal() {
        assertEquals(DragAxis.HORIZONTAL, SwipeScrub.axis(60f, 10f, 24f))
        assertEquals(DragAxis.HORIZONTAL, SwipeScrub.axis(-60f, 29f, 24f))
    }

    @Test
    fun diagonalOrVerticalIsVertical() {
        assertEquals(DragAxis.VERTICAL, SwipeScrub.axis(60f, 30f, 24f))
        assertEquals(DragAxis.VERTICAL, SwipeScrub.axis(5f, -80f, 24f))
    }

    @Test
    fun spanIsATenthClamped() {
        assertEquals(60_000L, SwipeScrub.spanMs(0L))
        assertEquals(60_000L, SwipeScrub.spanMs(300_000L)) // 5 min clip -> 30 s, raised to 1 min
        assertEquals(132_000L, SwipeScrub.spanMs(1_320_000L)) // 22 min episode
        assertEquals(300_000L, SwipeScrub.spanMs(7_200_000L)) // 2 h film -> 12 min, capped at 5
    }

    @Test
    fun targetFollowsTheFinger() {
        // Half the width of a 22-minute episode = 66 s.
        assertEquals(166_000L, SwipeScrub.targetMs(100_000L, 960f, 1920f, 1_320_000L))
        assertEquals(34_000L, SwipeScrub.targetMs(100_000L, -960f, 1920f, 1_320_000L))
    }

    @Test
    fun targetIsClampedToTheVideo() {
        assertEquals(0L, SwipeScrub.targetMs(10_000L, -1920f, 1920f, 600_000L))
        assertEquals(600_000L, SwipeScrub.targetMs(590_000L, 1920f, 1920f, 600_000L))
        assertEquals(0L, SwipeScrub.targetMs(10_000L, -1920f, 1920f, 0L))
    }

    @Test
    fun deltaIsTargetMinusStart() = assertEquals(-5_000L, SwipeScrub.deltaMs(20_000L, 15_000L))
}

class GestureEdgesTest {

    private val min = 63f // 24 dp at 2.625x

    @Test
    fun zeroInsetsStillKeepTheMinimumEdge() {
        val none = EdgeInsets()
        assertTrue(GestureEdges.excluded(10f, 500f, 1920f, 1080f, none, min))
        assertTrue(GestureEdges.excluded(1900f, 500f, 1920f, 1080f, none, min))
        assertTrue(GestureEdges.excluded(900f, 30f, 1920f, 1080f, none, min))
        assertTrue(GestureEdges.excluded(900f, 1060f, 1920f, 1080f, none, min))
        assertFalse(GestureEdges.excluded(64f, 64f, 1920f, 1080f, none, min))
        assertFalse(GestureEdges.excluded(960f, 540f, 1920f, 1080f, none, min))
    }

    @Test
    fun widerInsetsWin() {
        val gestures = EdgeInsets(left = 100, right = 100, bottom = 150)
        assertTrue(GestureEdges.excluded(90f, 500f, 1920f, 1080f, gestures, min))
        assertTrue(GestureEdges.excluded(900f, 940f, 1920f, 1080f, gestures, min))
        assertFalse(GestureEdges.excluded(110f, 500f, 1920f, 1080f, gestures, min))
    }
}
