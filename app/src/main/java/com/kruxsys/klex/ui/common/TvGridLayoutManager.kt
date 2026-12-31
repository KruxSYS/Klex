package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Rect
import android.view.FocusFinder
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.ui.ScreenEdge

/**
 * A grid for the D-pad: Up/Down move by exactly one row, in the same column.
 * ✅ When the row it needed wasn't laid out (or on the last row), GridLayoutManager fell back to the
 * next focusable child, so pressing Down moved to the card on the right. A screen of rows beyond
 * each edge is kept laid out as well, so moving into the rows around the grid finds the real row.
 *
 * [gridStart] is the adapter position of the first grid cell; anything before it (a header, hub
 * rows) is full width and uses the normal focus search.
 */
open class TvGridLayoutManager(
    context: Context,
    spanCount: Int,
    private val gridStart: () -> Int = { 0 },
    /** Adapter position just past the last grid cell; full-width items after it use the normal search. */
    private val gridEnd: (() -> Int)? = null
) : FittedGridLayoutManager(context, spanCount) {

    /**
     * ✅ D-pad only. The extra screen above and below exists so focus search finds a real row; touch
     * has no focus search, so there it is three times the binding for nothing - and with a paged grid
     * it is actively harmful: every bound placeholder records a Paging access hint, so the band above
     * the viewport kept asking for a prepend, and an A-Z jump walked the whole library back to 0.
     */
    private val keepRowsOffScreen = context.let { com.kruxsys.klex.DeviceProfile.isTv(it) }

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
        if (!keepRowsOffScreen) return
        extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], height)
        extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], height)
    }

    /**
     * ✅ Bring the whole row on screen, not just the focused view inside it: scrolling up to the filter
     * chips stopped with the library title cut off at the top (a hub row's title the same). Rows taller
     * than the list keep the default behaviour.
     */
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: View,
        rect: Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean
    ): Boolean {
        val space = height - paddingTop - paddingBottom
        if (getDecoratedMeasuredHeight(child) > space) {
            return super.requestChildRectangleOnScreen(parent, child, rect, immediate, focusedChildVisible)
        }
        val overTop = getDecoratedTop(child) - paddingTop
        val overBottom = getDecoratedBottom(child) - (height - paddingBottom)
        val dy = when {
            overTop < 0 -> overTop
            overBottom > 0 -> overBottom
            else -> 0
        }
        if (dy == 0) return false
        if (immediate) parent.scrollBy(0, dy) else parent.smoothScrollBy(0, dy)
        return true
    }

    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        if (direction == View.FOCUS_RIGHT) return rightOnTheSameLine(focused)
        if (direction != View.FOCUS_DOWN && direction != View.FOCUS_UP) return null
        val item = findContainingItemView(focused) ?: return null
        // ✅ Nothing stands above the list, but Android found the A–Z strip beside it and UP on a filter chip went there.
        if (direction == View.FOCUS_UP && getPosition(item) == 0) {
            val list = item.parent as? RecyclerView ?: return null
            return FocusFinder.getInstance().findNextFocus(list, focused, direction) ?: focused
        }
        val first = gridStart()
        val gridPos = getPosition(item) - first
        if (gridPos < 0) return null

        val end = gridEnd?.invoke() ?: itemCount
        if (first + gridPos >= end) return null
        val gridCount = end - first
        val row = gridPos / spanCount
        return if (direction == View.FOCUS_DOWN) {
            if (row >= (gridCount - 1) / spanCount) {
                // Last row: down into what follows the grid, else stay put.
                return if (end < itemCount) null else focused
            }
            findViewByPosition(first + minOf(gridPos + spanCount, gridCount - 1))
        } else {
            if (row == 0) return null // up out of the grid: normal search
            findViewByPosition(first + gridPos - spanCount)
        }
    }
}

/**
 * Where RIGHT goes from [focused] in a grid, when that isn't simply the next view (null: the normal search is right).
 * ✅ From the last card of a short row, or the last filter chip, Android found the nearest view further right on any
 * line and jumped up or down a row. RIGHT keeps to its line: what stands beside the grid there (the A–Z strip), else
 * the focus stays where it is.
 */
fun RecyclerView.LayoutManager.rightOnTheSameLine(focused: View): View? {
    val list = findContainingItemView(focused)?.parent as? RecyclerView ?: return null
    val finder = FocusFinder.getInstance()
    val next = finder.findNextFocus(list, focused, View.FOCUS_RIGHT) ?: return null
    if (onSameLine(focused, next)) return null
    return besideList(list, focused) ?: focused
}

private fun besideList(list: RecyclerView, focused: View): View? =
    (list.rootView as? ViewGroup)?.let { FocusFinder.getInstance().findNextFocus(it, focused, View.FOCUS_RIGHT) }
        ?.takeIf { list.findContainingItemView(it) == null && onSameLine(focused, it) }

/**
 * A sideways row of cards or chips.
 * ✅ RIGHT from its last card stays there unless something stands beside the row: from a row shorter than the screen
 * Android jumped to a button further right on another line.
 */
class RowLayoutManager(context: Context) : ListLayoutManager(context, sideways = true) {
    override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
        val item = findContainingItemView(focused)
        if (direction != View.FOCUS_RIGHT || item == null || getPosition(item) < itemCount - 1) return null
        val list = item.parent as? RecyclerView ?: return null
        return besideList(list, focused) ?: focused
    }
}

private fun onSameLine(a: View, b: View): Boolean {
    val at = IntArray(2).also(a::getLocationInWindow)[1]
    val other = IntArray(2).also(b::getLocationInWindow)[1]
    return ScreenEdge.onSameLine(at, at + a.height, other, other + b.height)
}
