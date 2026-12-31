package com.kruxsys.klex.ui.common

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A list or row for the D-pad that never lets go of its focused item.
 * ✅ Moving to an item off screen focuses it first and scrolls there after. When anything on the page asked for a new
 * layout in between (Home's hero changing its text), the list laid out only what was on screen: the item was thrown
 * away with the focus on it, and Android gave the focus to the first button of the page.
 */
open class ListLayoutManager(context: Context, sideways: Boolean = false) :
    LinearLayoutManager(context, if (sideways) RecyclerView.HORIZONTAL else RecyclerView.VERTICAL, false) {
    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
        keepFocusLaidOut(extraLayoutSpace)
    }

    override fun onAddFocusables(list: RecyclerView, views: ArrayList<View>, direction: Int, focusableMode: Int): Boolean =
        isEmptyList || super.onAddFocusables(list, views, direction, focusableMode)
}

/**
 * For onAddFocusables: true (nothing to add) while the list is empty.
 * ✅ An empty list offers itself instead of its items, and the remote's focus went where nothing shows it.
 */
internal val LinearLayoutManager.isEmptyList: Boolean get() = itemCount == 0

/** For calculateExtraLayoutSpace: as much room beyond the edges as the focused item needs to stay. */
internal fun LinearLayoutManager.keepFocusLaidOut(extraLayoutSpace: IntArray) {
    val item = focusedChild ?: return
    val beyond = if (orientation == RecyclerView.VERTICAL) {
        FocusRoom.beyond(getDecoratedTop(item), getDecoratedBottom(item), paddingTop, height - paddingBottom)
    } else {
        FocusRoom.beyond(getDecoratedLeft(item), getDecoratedRight(item), paddingLeft, width - paddingRight)
    }
    // Both ends: which one is the first depends on the reading direction.
    extraLayoutSpace[0] = maxOf(extraLayoutSpace[0], beyond)
    extraLayoutSpace[1] = maxOf(extraLayoutSpace[1], beyond)
}

object FocusRoom {
    /** How far an item reaches past the edges of its list; 0 while it is all on screen. */
    fun beyond(itemStart: Int, itemEnd: Int, listStart: Int, listEnd: Int): Int =
        maxOf(listStart - itemStart, itemEnd - listEnd, 0)
}
