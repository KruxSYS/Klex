package com.example.plexsync.ui.common

import android.content.Context
import android.graphics.Canvas
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * A row (season chips, a hub row of cards) that, when focus enters it from outside, focuses its
 * selected / last focused item.
 * ✅ Android otherwise picks the geometrically nearest item: coming up from the episodes or down
 * from Play switched season, and coming back up to a hub row landed on a different card.
 */
class SelectedFocusRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : RecyclerView(context, attrs) {

    /** Adapter position of the item to focus on entry, or [RecyclerView.NO_POSITION] for the nearest. */
    var selectedPosition: () -> Int = { NO_POSITION }

    /** Called with the adapter position of the item that just took focus. */
    var onChildFocused: ((Int) -> Unit)? = null

    private fun selectedView(): View? =
        selectedPosition().takeIf { it != NO_POSITION }
            ?.let { findViewHolderForAdapterPosition(it)?.itemView }
            ?.takeIf { it.isFocusable && it.isShown }

    /** Focus search from outside the row (the row is laid out): only the selected item is a candidate. */
    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (!hasFocus()) {
            val selected = selectedView()
            if (selected != null) {
                views.add(selected)
                return
            }
        }
        super.addFocusables(views, direction, focusableMode)
    }

    /**
     * The row itself is asked to take focus, e.g. after the list had to lay it out to move into it.
     * ✅ ViewGroup's default tries the children from the last one for UP/LEFT, so entering a row from
     * below focused its right-most card. Now: the selected item, else the first one.
     */
    override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: Rect?): Boolean {
        if (isComputingLayout) return false
        val selected = selectedView()
        if (selected != null && selected.requestFocus(direction, previouslyFocusedRect)) return true
        // The selected item is scrolled off screen: lay it out and focus it there. The default
        // below would have jumped to the first item (the season row snapped back to Season 1).
        val position = selectedPosition()
        if (position != NO_POSITION && position < (adapter?.itemCount ?: 0)) {
            scrollToPosition(position)
            post {
                findViewHolderForAdapterPosition(position)?.itemView
                    ?.requestFocus(direction, previouslyFocusedRect)
            }
            return true
        }
        return super.onRequestFocusInDescendants(View.FOCUS_DOWN, previouslyFocusedRect)
    }

    /** How far a horizontal row's cards may draw left of the row (room for the focused card's growth and ring). */
    private val leftBleed = 24f * resources.displayMetrics.density

    /**
     * ✅ Horizontal rows clip their cards just left of their start. Clipping is otherwise off (so focused
     * cards can grow), and cards scrolled off the left drew under the TV's see-through collapsed rail.
     */
    override fun dispatchDraw(canvas: Canvas) {
        if (layoutManager?.canScrollHorizontally() != true) return super.dispatchDraw(canvas)
        val save = canvas.save()
        canvas.clipRect(-leftBleed, -UNCLIPPED, UNCLIPPED, UNCLIPPED)
        super.dispatchDraw(canvas)
        canvas.restoreToCount(save)
    }

    override fun requestChildFocus(child: View, focused: View?) {
        super.requestChildFocus(child, focused)
        val position = getChildAdapterPosition(child)
        if (position != NO_POSITION) onChildFocused?.invoke(position)
    }

    private companion object {
        const val UNCLIPPED = 100_000f
    }
}
