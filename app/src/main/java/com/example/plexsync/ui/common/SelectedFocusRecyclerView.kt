package com.example.plexsync.ui.common

import android.content.Context
import android.util.AttributeSet
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * A row (e.g. season chips) that, when focus enters it from outside, focuses its selected item.
 * ✅ Android otherwise picks the geometrically nearest item, and since focusing a chip selects it,
 * coming up from the episodes or down from Play used to switch to another season.
 */
class SelectedFocusRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : RecyclerView(context, attrs) {

    /** Adapter position of the selected item, or [RecyclerView.NO_POSITION]. */
    var selectedPosition: () -> Int = { NO_POSITION }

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
}
