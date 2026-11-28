package com.kruxsys.klex.playback.touch

import com.kruxsys.klex.playback.touch.GestureCommand.RestoreControls
import com.kruxsys.klex.playback.touch.GestureCommand.ScrubCancel
import com.kruxsys.klex.playback.touch.GestureCommand.ScrubCommit
import com.kruxsys.klex.playback.touch.GestureCommand.ScrubPreview
import com.kruxsys.klex.playback.touch.GestureCommand.SeekStep
import com.kruxsys.klex.playback.touch.GestureCommand.ToggleControls
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The room contract: gestures change playback only through one SeekStep per tap (what ⏪ / ⏩ do, so a
 * room client's seek goes to the host as before) and one ScrubCommit when a swipe is released.
 */
class GestureInterpreterTest {

    private val w = 1920f
    private val h = 1080f
    private val dur = 600_000L
    private val edges = EdgeInsets()

    private fun gi() = GestureInterpreter(touchSlopPx = 20f, minEdgePx = 63f)

    private fun GestureInterpreter.tap(at: Long, x: Float, visible: Boolean = false): List<GestureCommand> {
        down(at, x, 500f, w, h, edges, positionMs = 100_000L)
        return up(at + 60, x, 500f, w, dur, visible)
    }

    private fun List<GestureCommand>.playbackChanges() = filter { it is SeekStep || it is ScrubCommit }

    @Test
    fun singleTapOnlyToggles() {
        assertEquals(listOf(ToggleControls), gi().tap(0, 960f))
    }

    @Test
    fun doubleTapsGiveExactlyOneSeekPerTap() {
        val g = gi()
        val all = mutableListOf<GestureCommand>()
        all += g.tap(0, 1700f)
        all += g.tap(200, 1700f)
        all += g.tap(600, 1700f)
        all += g.tap(1000, 1700f)
        assertEquals(
            listOf(SeekStep(true, 1), SeekStep(true, 2), SeekStep(true, 3)),
            all.playbackChanges()
        )
        assertEquals(listOf(ToggleControls, RestoreControls(false)), all.filterNot { it is SeekStep })
    }

    @Test
    fun leftDoubleTapSeeksBackOnce() {
        val g = gi()
        val all = g.tap(0, 200f) + g.tap(200, 200f)
        assertEquals(listOf(SeekStep(false, 1)), all.playbackChanges())
    }

    @Test
    fun swipeSeeksOnceOnReleaseNeverDuringTheMove() {
        val g = gi()
        val moves = mutableListOf<GestureCommand>()
        moves += g.down(0, 500f, 500f, w, h, edges, positionMs = 100_000L)
        for (x in listOf(510f, 540f, 700f, 900f, 1100f, 1460f)) moves += g.move(x, 505f, w, dur)
        assertTrue(moves.playbackChanges().isEmpty())
        assertTrue(moves.isNotEmpty() && moves.all { it is ScrubPreview })
        // Half the width of a 10-minute clip = 60 s (span clamps to 1 min per width).
        assertEquals(ScrubPreview(130_000L, 30_000L), moves.last())
        val release = g.up(900, 1460f, 505f, w, dur, controlsVisible = false)
        assertEquals(listOf(ScrubCommit(130_000L)), release)
    }

    @Test
    fun cancelledSwipeNeverSeeks() {
        val g = gi()
        g.down(0, 500f, 500f, w, h, edges, positionMs = 100_000L)
        g.move(900f, 500f, w, dur)
        assertEquals(listOf(ScrubCancel), g.cancel())
    }

    @Test
    fun swipeBackToTheStartDoesNotSeek() {
        val g = gi()
        g.down(0, 500f, 500f, w, h, edges, positionMs = 100_000L)
        g.move(900f, 500f, w, dur)
        assertEquals(listOf(ScrubCancel), g.up(500, 500f, 500f, w, dur, false))
    }

    @Test
    fun swipeFromTheEdgeIsIgnored() {
        val g = gi()
        val out = g.down(0, 10f, 500f, w, h, edges, positionMs = 100_000L) +
            g.move(400f, 500f, w, dur) + g.up(300, 800f, 500f, w, dur, false)
        assertTrue(out.isEmpty())
    }

    @Test
    fun verticalDragDoesNothing() {
        val g = gi()
        val out = g.down(0, 900f, 300f, w, h, edges, positionMs = 100_000L) +
            g.move(905f, 600f, w, dur) + g.up(300, 905f, 800f, w, dur, false)
        assertTrue(out.isEmpty())
    }

    @Test
    fun aSwipeBreaksADoubleTap() {
        val g = gi()
        g.tap(0, 1700f)
        g.down(150, 1700f, 500f, w, h, edges, positionMs = 100_000L)
        g.move(1300f, 500f, w, dur)
        g.up(400, 1300f, 500f, w, dur, false)
        assertEquals(listOf(ToggleControls), g.tap(500, 1700f))
    }
}
