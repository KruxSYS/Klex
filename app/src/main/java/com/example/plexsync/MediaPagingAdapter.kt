package com.example.plexsync

import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load

class MediaPagingAdapter(
    // ✅ NEW: also return the clicked adapter position
    private val onClick: (PlexMediaItem, Int) -> Unit
) : PagingDataAdapter<PlexMediaItem, MediaPagingAdapter.VH>(DIFF) {

    private var serverBaseUrl: String? = null
    private var token: String? = null

    fun setThumbContext(serverBaseUrl: String, token: String) {
        this.serverBaseUrl = serverBaseUrl
        this.token = token
        notifyItemRangeChanged(0, itemCount)
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<PlexMediaItem>() {
            override fun areItemsTheSame(oldItem: PlexMediaItem, newItem: PlexMediaItem): Boolean =
                oldItem.ratingKey == newItem.ratingKey

            override fun areContentsTheSame(oldItem: PlexMediaItem, newItem: PlexMediaItem): Boolean =
                oldItem == newItem
        }
    }

    inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_media_item, parent, false)
    ) {
        val card: LinearLayout = itemView.findViewById(R.id.card)
        val poster: ImageView = itemView.findViewById(R.id.poster)
        val title: TextView = itemView.findViewById(R.id.title)
        val sub: TextView = itemView.findViewById(R.id.sub)
        val summary: TextView = itemView.findViewById(R.id.summary)

        init {
            // ✅ Resolve the item at click time. The listener used to capture the item from the last
            // bind, so a recycled cell showing a placeholder still played whatever it showed before.
            card.setOnClickListener {
                val p = bindingAdapterPosition
                if (p == RecyclerView.NO_POSITION) return@setOnClickListener
                val item = peek(p) ?: return@setOnClickListener // page not loaded yet
                onClick(item, p)
            }

            // TV remote enter/center -> click
            card.setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN &&
                    (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                ) {
                    card.performClick()
                    true
                } else {
                    false
                }
            }
        }

        fun bind(item: PlexMediaItem) {
            title.text = item.title
            sub.text = listOfNotNull(item.type, item.year).joinToString(" • ")
            summary.text = item.summary ?: ""

            // Poster load
            val base = serverBaseUrl
            val tok = token
            val thumb = item.thumb

            if (base != null && tok != null && !thumb.isNullOrBlank()) {
                val posterUrl = PlexThumbs.buildPosterUrl(
                    serverBaseUrl = base,
                    token = tok,
                    thumbPath = thumb,
                    width = 240,
                    height = 360
                )

                poster.load(posterUrl) {
                    crossfade(true)
                    placeholder(android.R.color.darker_gray)
                    error(android.R.color.black)
                }
            } else {
                poster.dispose()
                poster.setImageResource(android.R.color.darker_gray)
            }
        }

        /** A position whose page hasn't loaded yet (enablePlaceholders = true): show nothing stale. */
        fun bindPlaceholder() {
            title.text = ""
            sub.text = ""
            summary.text = ""
            poster.dispose() // a late-arriving poster from the previous item must not land here
            poster.setImageResource(android.R.color.darker_gray)
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent)

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        if (item == null) holder.bindPlaceholder() else holder.bind(item)
    }
}
