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

    init {
        // RecyclerView's focus recovery finds a chip by item id first; without stable ids it looks
        // it up by position, and with no remembered position it falls back to the FIRST chip.
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = seasons[position].ratingKey.hashCode().toLong()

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

    /**
     * D-pad LEFT/RIGHT moves focus one chip, scrolling the row first when that chip is off screen.
     * ✅ RecyclerView's own focus search lays the next chip out but then leaves the focus where it
     * was (the row even jumped back to its first chip), so a show with more seasons than fit never
     * got past the last visible one.
     */
    private fun moveFocus(from: Int, delta: Int): Boolean {
        val rv = recyclerView ?: return false
        if (from == RecyclerView.NO_POSITION) return false
        val target = from + delta
        if (target !in 0 until itemCount) return false
        if (focusAt(rv, target)) return true
        val current = viewAt(rv, from) ?: return true
        val margin = (current.layoutParams as? ViewGroup.MarginLayoutParams)
            ?.let { if (delta > 0) it.marginEnd else it.marginStart } ?: 0
        // Off screen: scroll one chip over so the row lays the neighbour out, then focus it.
        rv.scrollBy(delta * (current.width + margin + 1), 0)
        if (focusAt(rv, target)) return true
        // Laid out a frame later.
        rv.post { if (rv.adapter === this) focusAt(rv, target) }
        return true
    }

    private fun viewAt(rv: RecyclerView, position: Int): View? =
        rv.findViewHolderForAdapterPosition(position)?.itemView

    private fun focusAt(rv: RecyclerView, position: Int): Boolean =
        viewAt(rv, position)?.requestFocus() == true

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
        // One key listener for OK, Up and the sideways moves (clickOnDpadCenter would replace it).
        itemView.setOnKeyListener { v, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    v.performClick()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> onUp()
                // LEFT at the first chip is left to the screen (it opens the menu). RIGHT is always
                // consumed: the framework's own search on this row moved focus to the first chip.
                KeyEvent.KEYCODE_DPAD_LEFT -> moveFocus(bindingAdapterPosition, -1)
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    moveFocus(bindingAdapterPosition, 1)
                    true
                }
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
