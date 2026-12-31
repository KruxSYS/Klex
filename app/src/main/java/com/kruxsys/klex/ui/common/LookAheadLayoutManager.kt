package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical list that keeps a row's height of the next rows in view. ✅ A focused row used to scroll flush to the
 * edge, hiding that more rows follow. RecyclerView clamps the scroll at the ends.
 */
open class LookAheadLayoutManager(context: Context) : ListLayoutManager(context) {
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean
    ): Boolean {
        // ✅ With the gap between the rows: without it the next row stopped a few pixels short of being whole.
        val gaps = (child.layoutParams as? ViewGroup.MarginLayoutParams)?.let { it.topMargin + it.bottomMargin } ?: 0
        val row = child.height + gaps
        val withNeighbours = Rect(rect).apply { top -= row; bottom += row }
        return super.requestChildRectangleOnScreen(parent, child, withNeighbours, immediate, focusedChildVisible)
    }
}
