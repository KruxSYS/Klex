package com.kruxsys.klex.ui.home

import android.os.Parcelable
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.CardAdapter
import com.kruxsys.klex.ui.common.RowLayoutManager
import com.kruxsys.klex.ui.common.SelectedFocusRecyclerView
import com.kruxsys.klex.ui.common.startOnKeyline

/** One horizontal row on Home. */
data class HubRow(val id: String, val title: String, val items: List<PlexItem>, val wide: Boolean)

class HubRowAdapter(
    private val server: () -> PlexServer?,
    private val onItemClick: (HubRow, PlexItem) -> Unit,
    /** Card size (CardSizes.scale). */
    private val scale: () -> Float = { 1f },
    /** A row was scrolled near its end (to load its next page); may be called again until the row grows. */
    private val onNearEnd: ((HubRow) -> Unit)? = null,
    /** A card took focus (Home's hero follows it). */
    private val onItemFocused: ((HubRow, PlexItem) -> Unit)? = null
) : ListAdapter<HubRow, HubRowAdapter.RowVH>(DIFF) {

    // Per row id, kept while rows scroll off screen and their views are recycled.
    private val focusedByRow = HashMap<String, Int>()
    private val scrollByRow = HashMap<String, Parcelable?>()

    inner class RowVH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_hub, parent, false)
    ) {
        val title: TextView = itemView.findViewById(R.id.hubTitle)
        val items: SelectedFocusRecyclerView = itemView.findViewById(R.id.hubItems)
        var boundId: String? = null
        var cards: CardAdapter? = null
        var appliedScale = Float.NaN

        init {
            items.layoutManager = RowLayoutManager(parent.context)
            items.itemAnimator = null
            items.startOnKeyline()
            // ✅ Coming back to a row focuses the card you left, not the one nearest the row you came from.
            items.selectedPosition = { boundId?.let { focusedByRow[it] } ?: RecyclerView.NO_POSITION }
            items.onChildFocused = { position -> boundId?.let { focusedByRow[it] = position } }
            // D-pad focus moves scroll the row as well, so this one check covers TV and touch.
            if (onNearEnd != null) items.addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                    val p = bindingAdapterPosition
                    if (dx <= 0 || p == RecyclerView.NO_POSITION) return
                    val last = (items.layoutManager as LinearLayoutManager).findLastVisibleItemPosition()
                    val count = items.adapter?.itemCount ?: 0
                    if (last >= count - NEAR_END) onNearEnd.invoke(getItem(p))
                }
            })
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = RowVH(parent)

    override fun onBindViewHolder(holder: RowVH, position: Int) {
        val row = getItem(position)
        holder.title.text = row.title

        // Poster and wide cards use different layouts, so a row only reuses an adapter of its own kind.
        val cards = holder.cards?.takeIf { holder.boundId == row.id } ?: CardAdapter(
            wide = row.wide,
            server = server,
            onClick = { item ->
                val p = holder.bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) onItemClick(getItem(p), item)
            },
            onFocused = onItemFocused?.let { cb ->
                { pos ->
                    val p = holder.bindingAdapterPosition
                    val item = holder.cards?.currentList?.getOrNull(pos)
                    if (p != RecyclerView.NO_POSITION && item != null) cb(getItem(p), item)
                }
            },
            scale = scale
        ).also {
            holder.cards = it
            holder.items.adapter = it
        }
        if (holder.boundId != row.id) {
            // A recycled view showing this row again scrolls back to where the row was.
            val saved = scrollByRow[row.id]
            if (saved != null) holder.items.layoutManager?.onRestoreInstanceState(saved)
            else holder.items.scrollToPosition(0)
        }
        holder.boundId = row.id
        cards.submitList(row.items)
        // The card size changed: the cards already bound resize on rebind.
        val s = scale()
        if (holder.appliedScale != s) {
            holder.appliedScale = s
            cards.notifyItemRangeChanged(0, cards.itemCount)
        }
    }

    override fun onViewRecycled(holder: RowVH) {
        holder.boundId?.let { scrollByRow[it] = holder.items.layoutManager?.onSaveInstanceState() }
    }

    override fun getItemViewType(position: Int): Int = if (getItem(position).wide) 1 else 0

    private companion object {
        const val NEAR_END = 6
        val DIFF = object : DiffUtil.ItemCallback<HubRow>() {
            override fun areItemsTheSame(oldItem: HubRow, newItem: HubRow) = oldItem.id == newItem.id
            override fun areContentsTheSame(oldItem: HubRow, newItem: HubRow) = oldItem == newItem
        }
    }
}
