package com.example.plexsync.ui.common

import android.content.Context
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

    override fun addFocusables(views: ArrayList<View>, direction: Int, focusableMode: Int) {
        if (!hasFocus()) {
            val selected = selectedPosition().takeIf { it != NO_POSITION }
                ?.let { findViewHolderForAdapterPosition(it)?.itemView }
            if (selected != null && selected.isFocusable && selected.isShown) {
                views.add(selected)
                return
            }
        }
        super.addFocusables(views, direction, focusableMode)
    }

    override fun requestChildFocus(child: View, focused: View?) {
        super.requestChildFocus(child, focused)
        val position = getChildAdapterPosition(child)
        if (position != NO_POSITION) onChildFocused?.invoke(position)
    }
}
