package com.kruxsys.klex.ui.details

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.PlexThumbs
import com.kruxsys.klex.R
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOrHoldOnDpadCenter
import com.kruxsys.klex.findActivity
import com.kruxsys.klex.ui.BrowseHost
import com.kruxsys.klex.ui.ItemActionTarget
import com.kruxsys.klex.ui.common.formatRuntime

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
        // Never notify on a focus change: notifyItemChanged schedules a layout, and RecyclerView's
        // focus recovery can then put focus on the first laid-out chip (Season 1) while the user is
        // scrolling past the visible seasons. That layout was also the source of the original
        // "computing layout" crash. Flipping the two chips in place needs no layout at all.
        val rv = recyclerView ?: return
        if (old >= 0) viewAt(rv, old)?.isActivated = false
        viewAt(rv, index)?.isActivated = true
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        this.recyclerView = null
    }

    override fun getItemCount() = seasons.size

    /**
     * D-pad LEFT/RIGHT moves focus one chip, laying the target out first when it is off screen.
     * ✅ `scrollToPositionWithOffset(target, 0)` scrolled the focused chip off the left edge; it was
     * recycled while focused, focus recovery scrolled back to the still-selected chip and the row
     * could never get past Season 9. Scrolling by exactly one chip step keeps the focused chip
     * attached and lays the target out synchronously (scrollBy fills without a layout pass).
     */
    private fun moveFocus(from: Int, delta: Int): Boolean {
        val rv = recyclerView ?: return false
        if (from == RecyclerView.NO_POSITION) return false
        val target = from + delta
        if (target !in 0 until itemCount) return false
        if (viewAt(rv, target) == null) {
            // The neighbour isn't laid out yet; requestFocus on it would silently fail.
            val fromView = viewAt(rv, from)
            val lm = rv.layoutManager
            if (fromView != null && lm != null) {
                val lp = fromView.layoutParams as? ViewGroup.MarginLayoutParams
                val step = lm.getDecoratedMeasuredWidth(fromView) +
                        (lp?.leftMargin ?: 0) + (lp?.rightMargin ?: 0)
                rv.scrollBy(delta * step, 0)
            } else {
                rv.scrollToPosition(target)
            }
        }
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

    /** A short download state for an episode ("Downloaded ✓", "↓ 42%"), shown after its runtime; null = none. */
    var downloadBadge: (PlexEpisode) -> String? = { null }

    /** Re-reads the download badges in place (a payload bind: focus and stills stay). */
    fun refreshBadges() {
        if (episodes.isNotEmpty()) notifyItemRangeChanged(0, episodes.size, BADGE)
    }

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.card_episode, parent, false)
    ) {
        val still: ImageView = itemView.findViewById(R.id.epStill)
        val watched: View = itemView.findViewById(R.id.epWatched)
        val progress: ProgressBar = itemView.findViewById(R.id.epProgress)
        val code: TextView = itemView.findViewById(R.id.epCode)
        val title: TextView = itemView.findViewById(R.id.epTitle)
        /** Only the TV row layout has a synopsis. */
        val summary: TextView? = itemView.findViewById(R.id.epSummary)
    }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = episodes[position].ratingKey.hashCode().toLong()

    /**
     * A whole season replaces the list. ✅ Range notifications, not notifyDataSetChanged: the episodes
     * are part of the Details page, and a data-set change there rebinds the header and the season
     * chips too (focus recovery then landed on the first chip). Never call this while the page is
     * computing a layout.
     */
    fun submit(list: List<PlexEpisode>) {
        val old = episodes.size
        episodes = list
        if (old > 0) notifyItemRangeRemoved(0, old)
        if (list.isNotEmpty()) notifyItemRangeInserted(0, list.size)
    }

    /** The same episodes with fresh progress / watched state, bound in place. */
    fun refresh(list: List<PlexEpisode>) {
        if (list.map { it.ratingKey } != episodes.map { it.ratingKey }) return submit(list)
        episodes = list
        notifyItemRangeChanged(0, list.size)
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
                ItemActionTarget(e.ratingKey, e.title, "episode", watched = e.isWatched, partlyWatched = e.progress != null, serverId = server()?.clientIdentifier)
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
        // TV rows highlight with their background and grow only slightly (a full-width row has no room).
        itemView.applyFocusScale(if (itemView.findViewById<View>(R.id.epSummary) != null) 1.02f else 1.05f)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.all { it === BADGE }) bindCode(holder, episodes[position])
        else onBindViewHolder(holder, position)
    }

    /** Runtime (TV) or "Episode N · runtime" (touch), then the download badge. */
    private fun bindCode(holder: VH, e: PlexEpisode) {
        val base = if (holder.summary != null) listOfNotNull(e.durationMs?.let { formatRuntime(it) })
        else listOfNotNull(e.episodeIndex?.let { "Episode $it" }, e.durationMs?.let { formatRuntime(it) })
        holder.code.text = (base + listOfNotNull(downloadBadge(e))).joinToString(" · ")
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val e = episodes[position]
        val summary = holder.summary
        if (summary != null) {
            // TV row: "3. Title", runtime on the right, synopsis below.
            holder.title.text = listOfNotNull(e.episodeIndex?.let { "$it." }, e.title).joinToString(" ")
            summary.text = e.summary.orEmpty()
            summary.visibility = if (e.summary.isNullOrBlank()) View.GONE else View.VISIBLE
        } else {
            holder.title.text = e.title
        }
        bindCode(holder, e)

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

/** EpisodeAdapter payload: only the download badge changed. */
private val BADGE = Any()
