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
                poster.setImageResource(android.R.color.darker_gray)
            }

            // ✅ Click: capture current adapter position at click time
            card.setOnClickListener {
                val p = bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) {
                    onClick(item, p)
                }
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
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent)

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position) ?: return
        holder.bind(item)
    }
}
