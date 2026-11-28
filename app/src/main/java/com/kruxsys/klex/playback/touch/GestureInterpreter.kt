package com.kruxsys.klex.playback.touch

/** What a gesture on the video asks the player screen to do. The activity carries these out. */
sealed class GestureCommand {
    object ToggleControls : GestureCommand() {
        override fun toString() = "ToggleControls"
    }

    data class RestoreControls(val visible: Boolean) : GestureCommand()

    /** One skip, exactly what ⏪ / ⏩ do ([count] = taps in this run, for the label). */
    data class SeekStep(val forward: Boolean, val count: Int) : GestureCommand()

    /** The finger is scrubbing: show [targetMs] and how far it is from where the drag began. Nothing seeks. */
    data class ScrubPreview(val targetMs: Long, val deltaMs: Long) : GestureCommand()

    /** The scrub was released: seek once, to [targetMs]. */
    data class ScrubCommit(val targetMs: Long) : GestureCommand()

    /** The scrub ended without a seek (cancelled by the system, or back where it began). */
    object ScrubCancel : GestureCommand() {
        override fun toString() = "ScrubCancel"
    }
}

/**
 * Touch events on the video in, [GestureCommand]s out, with no Android types (the MotionEvent glue feeds it).
 *
 * ✅ Playback is only ever changed through SeekStep (one per tap, as ⏪ / ⏩) and a single ScrubCommit on
 * release, so a room client's gestures reach the host the way its buttons do. Nothing here plays or pauses.
 */
class GestureInterpreter(
    private val touchSlopPx: Float,
    private val minEdgePx: Float,
    private val taps: TapTracker = TapTracker()
) {
    private var downMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var active = false
    private var edgeStart = false
    private var axis = DragAxis.UNDECIDED
    private var scrubStartMs = 0L
    private var lastTargetMs = 0L

    /** Whether a horizontal scrub is in progress. */
    val isScrubbing: Boolean get() = active && axis == DragAxis.HORIZONTAL

    fun down(timeMs: Long, x: Float, y: Float, width: Float, height: Float, edges: EdgeInsets, positionMs: Long): List<GestureCommand> {
        active = true
        downMs = timeMs
        downX = x
        downY = y
        axis = DragAxis.UNDECIDED
        edgeStart = GestureEdges.excluded(x, y, width, height, edges, minEdgePx)
        scrubStartMs = positionMs.coerceAtLeast(0L)
        lastTargetMs = scrubStartMs
        return emptyList()
    }

    fun move(x: Float, y: Float, width: Float, durationMs: Long): List<GestureCommand> {
        if (!active) return emptyList()
        val dx = x - downX
        if (axis == DragAxis.UNDECIDED) {
            axis = SwipeScrub.axis(dx, y - downY, touchSlopPx)
            // A drag that began in a system-gesture edge is the system's, never a scrub.
            if (axis == DragAxis.HORIZONTAL && edgeStart) axis = DragAxis.VERTICAL
            if (axis == DragAxis.HORIZONTAL) taps.reset()
        }
        if (axis != DragAxis.HORIZONTAL) return emptyList()
        lastTargetMs = SwipeScrub.targetMs(scrubStartMs, dx, width, durationMs)
        return listOf(GestureCommand.ScrubPreview(lastTargetMs, SwipeScrub.deltaMs(scrubStartMs, lastTargetMs)))
    }

    fun up(timeMs: Long, x: Float, y: Float, width: Float, durationMs: Long, controlsVisible: Boolean): List<GestureCommand> {
        if (!active) return emptyList()
        val out = move(x, y, width, durationMs).toMutableList()
        active = false
        return when (axis) {
            DragAxis.HORIZONTAL -> {
                out.clear()
                out += if (lastTargetMs != scrubStartMs) GestureCommand.ScrubCommit(lastTargetMs) else GestureCommand.ScrubCancel
                out
            }
            DragAxis.VERTICAL -> emptyList()
            DragAxis.UNDECIDED -> taps.onTap(downMs, timeMs, x, y, width, controlsVisible).map {
                when (it) {
                    is TapAction.Toggle -> GestureCommand.ToggleControls
                    is TapAction.Restore -> GestureCommand.RestoreControls(it.visible)
                    is TapAction.Seek -> GestureCommand.SeekStep(it.forward, it.count)
                }
            }
        }
    }

    /** The system took the gesture (or the view went away): never seek. */
    fun cancel(): List<GestureCommand> {
        val wasScrubbing = isScrubbing
        active = false
        axis = DragAxis.UNDECIDED
        return if (wasScrubbing) listOf(GestureCommand.ScrubCancel) else emptyList()
    }

    /** A new item or the player closing: forget pending taps and seek runs. */
    fun reset() {
        cancel()
        taps.reset()
    }
}
