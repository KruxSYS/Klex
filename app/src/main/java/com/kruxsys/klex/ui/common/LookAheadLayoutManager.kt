package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/**
 * A vertical list that keeps a row's height of the next rows in view. ✅ A focused row used to scroll flush to the
 * edge, hiding that more rows follow. RecyclerView clamps the scroll at the ends.
 */
open class LookAheadLayoutManager(context: Context) : LinearLayoutManager(context) {
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView, child: View, rect: Rect, immediate: Boolean, focusedChildVisible: Boolean
    ): Boolean {
        val withNeighbours = Rect(rect).apply { top -= child.height; bottom += child.height }
        return super.requestChildRectangleOnScreen(parent, child, withNeighbours, immediate, focusedChildVisible)
    }
}
