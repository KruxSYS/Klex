package com.kruxsys.klex.playback.touch

import kotlin.math.hypot

/** Where on the video a tap landed: thirds of the width. */
enum class TapZone { LEFT, CENTRE, RIGHT }

object TapZones {
    /** Left / centre / right third of [width]. Anything outside counts as the nearest side. */
    fun zoneOf(x: Float, width: Float): TapZone = when {
        width <= 0f -> TapZone.CENTRE
        x < width / 3f -> TapZone.LEFT
        x >= width * 2f / 3f -> TapZone.RIGHT
        else -> TapZone.CENTRE
    }
}

/** What a tap on the video asks for (touch only). */
sealed class TapAction {
    /** Show the controls if hidden, hide them if shown. */
    object Toggle : TapAction() {
        override fun toString() = "Toggle"
    }

    /** Undo a toggle a double-tap turned out to follow: put the controls back to [visible]. */
    data class Restore(val visible: Boolean) : TapAction()

    /** Skip once by the Settings amount; [count] is the taps in this run (for the "+60 s" label). */
    data class Seek(val forward: Boolean, val count: Int) : TapAction()
}

/**
 * Tap, double-tap and chained taps on the video, with no Android types so it can be unit tested.
 *
 * ✅ The first tap toggles the controls at once: waiting out the double-tap timeout first made every tap
 * feel late. If a second tap on the same side follows within [doubleTapTimeoutMs] (counted from the first
 * tap's release, like Android's GestureDetector) and [doubleTapSlopPx], the toggle is undone and it skips.
 * Further taps within [chainMs] of the last keep skipping: on the same side the count goes up, the other
 * side turns round and starts again, the centre leaves seek mode and toggles.
 */
class TapTracker(
    private val doubleTapTimeoutMs: Long = 300L,
    private val doubleTapSlopPx: Float = Float.MAX_VALUE,
    private val chainMs: Long = 800L
) {
    private class Tap(val upMs: Long, val x: Float, val y: Float, val zone: TapZone, val controlsWereVisible: Boolean)

    /** The last single tap that could still become a double-tap. */
    private var pending: Tap? = null

    /** The side being skipped on, or null when not in seek mode. */
    private var seekZone: TapZone? = null
    private var seekCount = 0
    private var lastSeekUpMs = 0L

    /** Whether a tap at [nowMs] would still add to the current run of skips. */
    fun inSeekMode(nowMs: Long): Boolean = seekZone != null && nowMs - lastSeekUpMs <= chainMs

    /**
     * A tap pressed at [downMs] and released at [upMs] at ([x], [y]) on a video [width] wide, with the
     * controls [controlsVisible] before this tap.
     */
    fun onTap(downMs: Long, upMs: Long, x: Float, y: Float, width: Float, controlsVisible: Boolean): List<TapAction> {
        val zone = TapZones.zoneOf(x, width)

        val side = seekZone
        if (side != null) {
            if (downMs - lastSeekUpMs <= chainMs) {
                when (zone) {
                    TapZone.CENTRE -> leaveSeekMode()
                    side -> {
                        seekCount++
                        lastSeekUpMs = upMs
                        return listOf(TapAction.Seek(forward = side == TapZone.RIGHT, count = seekCount))
                    }
                    else -> {
                        seekZone = zone
                        seekCount = 1
                        lastSeekUpMs = upMs
                        return listOf(TapAction.Seek(forward = zone == TapZone.RIGHT, count = 1))
                    }
                }
            } else {
                leaveSeekMode()
            }
        }

        val first = pending
        if (first != null && zone != TapZone.CENTRE && zone == first.zone &&
            downMs - first.upMs in 0..doubleTapTimeoutMs &&
            hypot((x - first.x).toDouble(), (y - first.y).toDouble()) <= doubleTapSlopPx
        ) {
            pending = null
            seekZone = zone
            seekCount = 1
            lastSeekUpMs = upMs
            return listOf(TapAction.Restore(first.controlsWereVisible), TapAction.Seek(forward = zone == TapZone.RIGHT, count = 1))
        }

        pending = Tap(upMs, x, y, zone, controlsVisible)
        return listOf(TapAction.Toggle)
    }

    /** Forget everything (a new item, the player closing, a swipe). */
    fun reset() {
        pending = null
        leaveSeekMode()
    }

    private fun leaveSeekMode() {
        seekZone = null
        seekCount = 0
    }
}
