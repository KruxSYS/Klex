package com.example.plexsync.ui.common

import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import com.example.plexsync.PlexItem
import com.example.plexsync.PlexServer

/** A fixed list of item cards (hub rows, search results). [scale] is the card size (CardSizes.scale). */
class CardAdapter(
    private val wide: Boolean,
    private val server: () -> PlexServer?,
    private val onClick: (PlexItem) -> Unit,
    private val onFocused: ((Int) -> Unit)? = null,
    private val scale: () -> Float = { 1f }
) : ListAdapter<PlexItem, ItemCardViewHolder>(ITEM_DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemCardViewHolder =
        ItemCardViewHolder(parent, wide).apply {
            setCallbacks(onClick = { p -> getItem(p)?.let(onClick) }, onFocused = onFocused)
        }

    override fun onBindViewHolder(holder: ItemCardViewHolder, position: Int) {
        holder.setScale(scale())
        holder.bind(getItem(position), server())
    }
}

val ITEM_DIFF = object : DiffUtil.ItemCallback<PlexItem>() {
    override fun areItemsTheSame(oldItem: PlexItem, newItem: PlexItem) = oldItem.ratingKey == newItem.ratingKey
    override fun areContentsTheSame(oldItem: PlexItem, newItem: PlexItem) = oldItem == newItem
}
