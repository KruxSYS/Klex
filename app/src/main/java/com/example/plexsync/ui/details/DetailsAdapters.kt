package com.example.plexsync.ui.details

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import com.example.plexsync.loadPlexImage
import com.example.plexsync.PlexEpisode
import com.example.plexsync.PlexSeason
import com.example.plexsync.PlexServer
import com.example.plexsync.PlexThumbs
import com.example.plexsync.R
import com.example.plexsync.applyFocusScale
import com.example.plexsync.clickOrHoldOnDpadCenter
import com.example.plexsync.findActivity
import com.example.plexsync.ui.BrowseHost
import com.example.plexsync.ui.ItemActionTarget
import com.example.plexsync.ui.common.formatRuntime

class SeasonChipAdapter(
    private val onSelected: (Int) -> Unit,
    /** D-pad Up on a chip; true when handled. */
    private val onUp: () -> Boolean
) : RecyclerView.Adapter<SeasonChipAdapter.VH>() {

    private var seasons: List<PlexSeason> = emptyList()
    private var recyclerView: RecyclerView? = null
    var selectedIndex = -1
        private set

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.chip_season, parent, false)
    ) {
        val chip = itemView as TextView
    }

    fun submit(list: List<PlexSeason>, selected: Int) {
        seasons = list
        selectedIndex = selected
        @Suppress("NotifyDataSetChanged") // small, fully replaced list
        notifyDataSetChanged()
    }

    fun select(index: Int) {
        if (index == selectedIndex) return
        val old = selectedIndex
        selectedIndex = index
        // A focus change can arrive while the row is laying out or scrolling to the focused chip
        // (Android refocuses a chip that scrolls back into view), and notifying then crashes the
        // app. The chips' activation state can only change after that layout.
        val rv = recyclerView
        if (rv != null && (rv.isComputingLayout || rv.isAnimating)) {
            rv.post {
                if (old >= 0) notifyItemChanged(old)
                notifyItemChanged(index)
            }
            return
        }
        if (old >= 0) notifyItemChanged(old)
        notifyItemChanged(index)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = null
    }

    override fun getItemCount() = seasons.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent).apply {
        // Moving focus across the chips switches season (episodes are cached per season).
        itemView.setOnFocusChangeListener { _, hasFocus ->
            val p = bindingAdapterPosition
            if (hasFocus && p != RecyclerView.NO_POSITION) onSelected(p)
        }
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onSelected(p)
        }
        // One key listener for OK and Up (clickOnDpadCenter would replace it).
        itemView.setOnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    v.performClick()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> onUp()
                else -> false
            }
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = seasons[position]
        holder.chip.text = when (s.index) {
            null -> s.title
            0 -> "Specials"
            else -> "Season ${s.index}"
        }
        holder.chip.isActivated = position == selectedIndex
    }
}

/** The episodes of a season as a grid of 16:9 cards. */
class EpisodeAdapter(
    private val server: () -> PlexServer?,
    private val onClick: (PlexEpisode) -> Unit,
    private val onFocused: (PlexEpisode) -> Unit
) : RecyclerView.Adapter<EpisodeAdapter.VH>() {

    var episodes: List<PlexEpisode> = emptyList()
        private set

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.card_episode, parent, false)
    ) {
        val still: ImageView = itemView.findViewById(R.id.epStill)
        val watched: View = itemView.findViewById(R.id.epWatched)
        val progress: ProgressBar = itemView.findViewById(R.id.epProgress)
        val code: TextView = itemView.findViewById(R.id.epCode)
        val title: TextView = itemView.findViewById(R.id.epTitle)
    }

    fun submit(list: List<PlexEpisode>) {
        episodes = list
        @Suppress("NotifyDataSetChanged") // a whole season replaces the list
        notifyDataSetChanged()
    }

    override fun getItemCount() = episodes.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent).apply {
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onClick(episodes[p])
        }
        itemView.clickOrHoldOnDpadCenter {
            val p = bindingAdapterPosition
            if (p == RecyclerView.NO_POSITION) return@clickOrHoldOnDpadCenter
            val e = episodes[p]
            (itemView.context.findActivity() as? BrowseHost)?.showItemActions(
                ItemActionTarget(e.ratingKey, e.title, "episode", watched = e.isWatched, partlyWatched = e.progress != null)
            )
        }
        itemView.setOnFocusChangeListener { v, hasFocus ->
            if (hasFocus) {
                // ✅ The first column grows to the right: growing both ways, its focus ring was cut off at the left.
                val firstColumn = (v.layoutParams as? GridLayoutManager.LayoutParams)?.spanIndex == 0
                v.pivotX = if (firstColumn) 0f else v.width / 2f
                v.pivotY = v.height / 2f
            }
            val p = bindingAdapterPosition
            if (hasFocus && p != RecyclerView.NO_POSITION) onFocused(episodes[p])
        }
        itemView.applyFocusScale(1.05f)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val e = episodes[position]
        holder.code.text = listOfNotNull(
            e.episodeIndex?.let { "Episode $it" },
            e.durationMs?.let { formatRuntime(it) }
        ).joinToString(" · ")
        holder.title.text = e.title

        // Rounded in the bitmap too: clipToOutline alone left square corners on a SHIELD.
        holder.still.loadPlexImage(
            server(), e.thumb, 400, 225,
            cornerRadiusPx = holder.itemView.resources.getDimension(R.dimen.card_radius)
        )

        val pct = e.progress
        holder.progress.visibility = if (pct != null) View.VISIBLE else View.GONE
        if (pct != null) holder.progress.progress = (pct * 1000).toInt()
        holder.watched.visibility = if (e.isWatched && pct == null) View.VISIBLE else View.GONE
    }
}
