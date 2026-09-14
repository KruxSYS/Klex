package com.example.plexsync.ui.common

import androidx.recyclerview.widget.RecyclerView

/**
 * A recycled-view pool for grids of cards. ✅ RecyclerView keeps only 5 spare views per type, fewer
 * than a row of cards, so every new row inflated cards from scratch: measured as 250 ms pauses on a
 * SHIELD when scrolling a library onto a new row.
 */
class CardViewPool(private val maxPerType: Int = 40) : RecyclerView.RecycledViewPool() {
    override fun putRecycledView(scrap: RecyclerView.ViewHolder) {
        setMaxRecycledViews(scrap.itemViewType, maxPerType)
        super.putRecycledView(scrap)
    }
}

/** Grid settings shared by the card grids: a large pool, a small cache for scrolling back, fixed size. */
fun RecyclerView.tuneForCardGrid() {
    setRecycledViewPool(CardViewPool())
    setItemViewCacheSize(14)
    setHasFixedSize(true)
}
