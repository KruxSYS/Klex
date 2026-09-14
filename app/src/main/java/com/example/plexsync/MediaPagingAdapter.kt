package com.example.plexsync

import android.view.ViewGroup
import androidx.paging.PagingDataAdapter
import com.example.plexsync.ui.common.ITEM_DIFF
import com.example.plexsync.ui.common.ItemCardViewHolder

/** The library grid: poster cards over paged data with placeholders. [scale] is the card size (CardSizes.scale). */
class MediaPagingAdapter(
    private val server: () -> PlexServer?,
    private val onClick: (PlexItem, Int) -> Unit,
    private val onFocused: (Int) -> Unit,
    private val scale: () -> Float = { 1f }
) : PagingDataAdapter<PlexItem, ItemCardViewHolder>(ITEM_DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemCardViewHolder =
        ItemCardViewHolder(parent, wide = false).apply {
            // ✅ Resolve the item at click time; a placeholder (page not loaded yet) does nothing.
            setCallbacks(
                onClick = { p -> peek(p)?.let { onClick(it, p) } },
                onFocused = onFocused
            )
        }

    override fun onBindViewHolder(holder: ItemCardViewHolder, position: Int) {
        holder.setScale(scale())
        val item = getItem(position)
        if (item == null) holder.bindPlaceholder() else holder.bind(item, server())
    }
}
