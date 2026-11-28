package com.kruxsys.klex.playback.touch

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Touch gestures on the video (TOUCH ONLY: installed with setOnTouchListener behind DeviceProfile.isTouch).
 *
 * Buttons, the time bar, the prompts and the clickable header/panel take their own touches first, so only
 * touches on the picture itself arrive here. ✅ This replaces PlayerView's own click-to-toggle: its view
 * was focusable in touch mode, so every other tap was spent moving focus and never toggled.
 */
class PlayerGestures(private val view: View, private val host: Host) : View.OnTouchListener {

    /** What the player screen does for each command; playback only changes through seekStep / scrubCommit. */
    interface Host {
        /** False in PiP, with a panel open, or with nothing loaded: touches pass through untouched. */
        val gesturesEnabled: Boolean
        val controlsVisible: Boolean
        val positionMs: Long
        val durationMs: Long
        fun toggleControls()
        fun restoreControls(visible: Boolean)
        fun seekStep(forward: Boolean, count: Int)
        fun scrubPreview(targetMs: Long, deltaMs: Long)
        fun scrubCommit(targetMs: Long)
        fun scrubCancel()
    }

    private val config = ViewConfiguration.get(view.context)
    private val density = view.resources.displayMetrics.density

    private val interpreter = GestureInterpreter(
        touchSlopPx = config.scaledTouchSlop.toFloat(),
        minEdgePx = GestureEdges.MIN_EDGE_DP * density,
        taps = TapTracker(
            doubleTapTimeoutMs = ViewConfiguration.getDoubleTapTimeout().toLong(),
            doubleTapSlopPx = config.scaledDoubleTapSlop.toFloat()
        )
    )

    private var tracking = false

    @SuppressLint("ClickableViewAccessibility") // nothing to click: taps toggle the controls, done in Host
    override fun onTouch(v: View, event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            if (!host.gesturesEnabled) {
                tracking = false
                return false
            }
            tracking = true
            run(interpreter.down(event.eventTime, event.x, event.y, v.width.toFloat(), v.height.toFloat(), edges(v), host.positionMs))
            return true
        }
        if (!tracking) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> run(interpreter.move(event.x, event.y, v.width.toFloat(), host.durationMs))
            MotionEvent.ACTION_UP -> {
                tracking = false
                run(interpreter.up(event.eventTime, event.x, event.y, v.width.toFloat(), host.durationMs, host.controlsVisible))
            }
            MotionEvent.ACTION_CANCEL -> {
                tracking = false
                run(interpreter.cancel())
            }
            // A second finger: not a gesture we know; let the current one finish as it is.
        }
        return true
    }

    /** A new item or the player closing. */
    fun reset() {
        tracking = false
        interpreter.reset()
    }

    private fun edges(v: View): EdgeInsets {
        val insets = ViewCompat.getRootWindowInsets(v) ?: return EdgeInsets()
        val g = insets.getInsets(WindowInsetsCompat.Type.systemGestures() or WindowInsetsCompat.Type.mandatorySystemGestures())
        return EdgeInsets(g.left, g.top, g.right, g.bottom)
    }

    private fun run(commands: List<GestureCommand>) {
        for (c in commands) when (c) {
            is GestureCommand.ToggleControls -> host.toggleControls()
            is GestureCommand.RestoreControls -> host.restoreControls(c.visible)
            is GestureCommand.SeekStep -> host.seekStep(c.forward, c.count)
            is GestureCommand.ScrubPreview -> host.scrubPreview(c.targetMs, c.deltaMs)
            is GestureCommand.ScrubCommit -> host.scrubCommit(c.targetMs)
            is GestureCommand.ScrubCancel -> host.scrubCancel()
        }
    }
}
