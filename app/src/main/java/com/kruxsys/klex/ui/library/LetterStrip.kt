package com.kruxsys.klex.ui.library

import android.annotation.SuppressLint
import android.content.Context
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.widget.LinearLayout

/**
 * The A–Z strip. On touch it takes the finger as one target: slide along it, the letter is picked when the finger
 * lifts. ✅ 27 letters share the screen's height, so each is far smaller than a fingertip and a tap often hit the
 * one beside it. On a TV ([onSlide] unset) it is a plain column of letters.
 */
class LetterStrip @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {

    /** The letter under the finger, by index, and its middle's y in this view; null when the finger has gone. */
    var onSlide: ((index: Int?, y: Float) -> Unit)? = null
    var onPicked: ((index: Int) -> Unit)? = null

    private var current: Int? = null

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = onSlide != null

    // Screen readers use the letters themselves, which keep their click.
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val slide = onSlide ?: return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val index = LibraryScroll.letterAt(event.y, paddingTop, height - paddingTop - paddingBottom, childCount) ?: return true
                if (index == current) return true
                if (current != null) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                current = index
                val letter = getChildAt(index)
                slide(index, (letter.top + letter.bottom) / 2f)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val index = current
                current = null
                slide(null, 0f)
                if (event.actionMasked == MotionEvent.ACTION_UP) index?.let { onPicked?.invoke(it) }
            }
        }
        return true
    }
}
