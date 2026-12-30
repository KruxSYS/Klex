package com.kruxsys.klex.ui.common

import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePaddingRelative
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.R

/*
 * One left edge per screen (`content_padding_start`): titles, chips, row headings and the pictures below them.
 * A card's picture stands inside its view (`card_ring_inset` leaves room for the focus ring, a round photo is
 * narrower than its card), so card rows and grids start that much further left.
 */

/**
 * The first card's picture of a sideways row stands on the screen's edge line, [insetPx] into its card. On touch
 * the row itself reaches the screen's edge (`row_bleed`), so cards slide out of sight instead of vanishing at the
 * line. [frame] is what clips the row, where that isn't the row itself.
 */
fun RecyclerView.startOnKeyline(insetPx: Int = resources.getDimensionPixelSize(R.dimen.card_ring_inset), frame: View = this) {
    val bleed = maxOf(resources.getDimensionPixelSize(R.dimen.row_bleed), insetPx)
    frame.updateLayoutParams<ViewGroup.MarginLayoutParams> { marginStart = -bleed }
    updatePaddingRelative(start = bleed - insetPx)
}

/** A row of people: their round photos are narrower than the cards they stand in. */
fun RecyclerView.startOnPersonKeyline() = startOnKeyline(
    (resources.getDimensionPixelSize(R.dimen.person_card_width) - resources.getDimensionPixelSize(R.dimen.person_photo_size)) / 2
)

/** The same for the cards of a grid: moves those at the positions [isCard] picks out, without changing their size. */
class GridOnKeyline(private val insetPx: Int, private val isCard: (Int) -> Boolean) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val pos = parent.getChildAdapterPosition(view)
        if (pos == RecyclerView.NO_POSITION || !isCard(pos)) return
        if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL) outRect.set(insetPx, 0, -insetPx, 0) else outRect.set(-insetPx, 0, insetPx, 0)
    }
}
