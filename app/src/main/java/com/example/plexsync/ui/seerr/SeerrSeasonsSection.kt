package com.example.plexsync.ui.seerr

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.PlexItem
import com.example.plexsync.R
import com.example.plexsync.seerr.MediaStatus
import com.example.plexsync.seerr.SeerrApi
import com.example.plexsync.seerr.SeerrEpisode
import com.example.plexsync.seerr.SeerrSeason
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.common.OptionsAdapter
import com.example.plexsync.ui.common.SelectedFocusRecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/**
 * A series' seasons and episodes on its Seerr page: which are on Plex, which aren't, which haven't aired.
 *
 * ✅ Seerr only knows availability per season (its episode lists are TMDB's), so episodes are matched
 * against the show on Plex (/allLeaves, by season and episode number). Without the show on Plex, or if
 * that fails, the season's own status from Seerr stands in.
 */
class SeerrSeasonsSection(
    private val pane: View,
    private val summary: TextView,
    private val chips: SelectedFocusRecyclerView,
    private val episodes: SelectedFocusRecyclerView,
    private val info: TextView,
    private val seerr: SeerrApi,
    private val scope: LifecycleCoroutineScope,
    /** An episode that's on Plex was picked: open it there. */
    private val onOpenOnPlex: (PlexItem) -> Unit,
    private val onMessage: (String) -> Unit
) {
    /** A season as the section shows it; [requested] = in an active request. */
    class Season(val season: SeerrSeason, val requested: Boolean)

    private var tmdbId = 0
    private var seasons: List<Season> = emptyList()
    /** Plex episodes by season and episode number; null when unknown (not on Plex, or Plex didn't answer). */
    private var onPlex: Map<Int, Map<Int, PlexItem>>? = null
    private var shownSeason: Int? = null
    private var shownEpisodes: List<SeerrEpisode> = emptyList()
    private var loadJob: Job? = null

    private val chipAdapter = ChipAdapter(onSelected = ::select)
    private val episodeAdapter = OptionsAdapter(emptyList()) { i -> onEpisodePicked(i) }

    init {
        chips.layoutManager = LinearLayoutManager(chips.context, LinearLayoutManager.HORIZONTAL, false)
        chips.adapter = chipAdapter
        chips.itemAnimator = null
        // Entering the chips lands on the season being shown.
        chips.selectedPosition = { chipAdapter.selected }
        episodes.layoutManager = LinearLayoutManager(episodes.context)
        episodes.adapter = episodeAdapter
        episodes.itemAnimator = null
        episodes.onChildFocused = { p -> showInfo(shownEpisodes.getOrNull(p)) }
    }

    val isShown: Boolean get() = pane.visibility == View.VISIBLE

    /** Show [list] (season 0 already left out unless allowed), with [plex] episodes when known. */
    fun bind(tmdbId: Int, list: List<Season>, plex: Map<Int, Map<Int, PlexItem>>?) {
        val first = this.tmdbId != tmdbId || seasons.isEmpty()
        this.tmdbId = tmdbId
        seasons = list
        onPlex = plex
        pane.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        if (list.isEmpty()) return

        val keep = shownSeason?.takeIf { s -> list.any { it.season.number == s } }
        // Open on the first season with something missing (what you came to check), else the first.
        val start = keep ?: (list.firstOrNull { (plexCount(it) ?: 0) < it.season.episodeCount && it.season.status != MediaStatus.AVAILABLE } ?: list.first()).season.number
        chipAdapter.submit(list.map(::chipLabel), list.indexOfFirst { it.season.number == start })
        if (first || keep == null) {
            shownSeason = null
            select(list.indexOfFirst { it.season.number == start })
        } else {
            renderEpisodes() // statuses may have changed (a request)
        }
    }

    /** "On Plex: 24 of 30 episodes", over every season, when Plex was checked. */
    fun overallLine(): String? {
        if (onPlex == null) return null
        val total = seasons.sumOf { it.season.episodeCount }
        if (total == 0) return null
        val have = seasons.sumOf { plexCount(it) ?: 0 }
        return "On Plex: $have of $total episodes"
    }

    // ------------------- seasons -------------------

    private fun plexCount(s: Season): Int? = onPlex?.let { it[s.season.number]?.size ?: 0 }

    private fun seasonName(n: Int) = if (n == 0) "Specials" else "Season $n"

    private fun chipLabel(s: Season): String {
        val name = seasonName(s.season.number)
        val have = plexCount(s)
        val total = s.season.episodeCount
        return when {
            have != null && total > 0 && have >= total -> "$name ✓"
            have != null && have > 0 -> "$name · $have/$total"
            have == null && s.season.status == MediaStatus.AVAILABLE -> "$name ✓"
            have == null && s.season.status == MediaStatus.PARTIALLY_AVAILABLE -> "$name · partly"
            s.requested -> "$name · requested"
            else -> name
        }
    }

    private fun select(index: Int) {
        val s = seasons.getOrNull(index) ?: return
        chipAdapter.select(index)
        // ✅ Focusing the chip already shown must not rebuild the list (as on Details).
        if (s.season.number == shownSeason) return
        shownSeason = s.season.number
        shownEpisodes = emptyList()
        episodeAdapter.submit(emptyList())
        showInfo(null)
        summary.text = "${seasonName(s.season.number)} · loading episodes…"
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val list = withContext(Dispatchers.IO) { seerr.episodes(tmdbId, s.season.number) }
                if (shownSeason != s.season.number) return@launch
                shownEpisodes = list
                renderEpisodes()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                summary.text = "${seasonName(s.season.number)} · couldn't load its episodes"
            }
        }
    }

    // ------------------- episodes -------------------

    private fun currentSeason(): Season? = seasons.firstOrNull { it.season.number == shownSeason }

    /** On Plex: true / false, or null when it can't be told (Plex not checked, season partly there). */
    private fun isOnPlex(s: Season, e: SeerrEpisode): Boolean? {
        onPlex?.let { return it[s.season.number]?.containsKey(e.number) == true }
        return when (s.season.status) {
            MediaStatus.AVAILABLE -> true
            MediaStatus.UNKNOWN, MediaStatus.DELETED, MediaStatus.PENDING, MediaStatus.PROCESSING -> false
            else -> null
        }
    }

    private fun renderEpisodes() {
        val s = currentSeason() ?: return
        val today = LocalDate.now()
        val aired = shownEpisodes.filter { airDate(it)?.isAfter(today) == false }
        val have = shownEpisodes.count { isOnPlex(s, it) == true }
        val toCome = shownEpisodes.size - aired.size
        summary.text = listOfNotNull(
            seasonName(s.season.number),
            if (shownEpisodes.isEmpty()) "no episodes listed" else "$have of ${aired.size} aired on Plex",
            "$toCome to come".takeIf { toCome > 0 },
            "requested".takeIf { s.requested && have < aired.size }
        ).joinToString(" · ")

        episodeAdapter.update(shownEpisodes.map { e ->
            val on = isOnPlex(s, e)
            val date = airDate(e)
            val sub = when {
                on == true -> listOfNotNull("On Plex", date?.let { "aired ${format(it)}" }).joinToString(" · ")
                date == null -> "Not aired yet"
                date.isAfter(today) -> "Airs ${format(date)}"
                on == null -> "Aired ${format(date)}"
                s.requested -> "Not on Plex yet · requested"
                else -> "Not on Plex · aired ${format(date)}"
            }
            PanelOption("${e.number}. ${e.name}", sub, checked = on == true)
        })
    }

    private fun onEpisodePicked(i: Int) {
        val s = currentSeason() ?: return
        val e = shownEpisodes.getOrNull(i) ?: return
        val plex = onPlex?.get(s.season.number)?.get(e.number)
        if (plex != null) {
            onOpenOnPlex(plex)
            return
        }
        showInfo(e)
        val date = airDate(e)
        onMessage(
            when {
                date == null || date.isAfter(LocalDate.now()) -> "${e.name} hasn't aired yet"
                isOnPlex(s, e) == true -> "${e.name} is on Plex"
                s.requested -> "${e.name} isn't on Plex yet; its season is requested"
                else -> "${e.name} isn't on Plex: request ${seasonName(s.season.number)} to get it"
            }
        )
    }

    private fun showInfo(e: SeerrEpisode?) {
        val text = e?.overview?.takeIf { it.isNotBlank() }
        info.text = text.orEmpty()
        info.visibility = if (text != null) View.VISIBLE else View.GONE
    }

    private fun airDate(e: SeerrEpisode): LocalDate? = e.airDate?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }

    private fun format(d: LocalDate): String = d.format(DATE)

    // ------------------- focus -------------------

    fun hasFocusInEpisodes(focus: View?) = isInside(focus, episodes)
    fun hasFocusInChips(focus: View?) = isInside(focus, chips)

    /** Focus the chip of the season shown; false when there's none. */
    fun focusChips(): Boolean {
        val index = chipAdapter.selected.takeIf { it >= 0 } ?: return false
        val chip = chips.findViewHolderForAdapterPosition(index)?.itemView
        if (chip != null && chip.requestFocus()) return true
        chips.scrollToPosition(index)
        chips.post { chips.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
        return true
    }

    private fun isInside(child: View?, parent: View): Boolean {
        var v: View? = child
        while (v != null) {
            if (v === parent) return true
            v = v.parent as? View
        }
        return false
    }

    /** Season chips: focusing or picking one shows its episodes. */
    private class ChipAdapter(private val onSelected: (Int) -> Unit) : RecyclerView.Adapter<ChipAdapter.VH>() {
        private var labels: List<String> = emptyList()
        var selected = -1
            private set

        class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.chip_season, parent, false)
        ) {
            val chip = itemView as TextView
        }

        fun submit(list: List<String>, selectedIndex: Int) {
            labels = list
            selected = selectedIndex
            @Suppress("NotifyDataSetChanged") // a handful of chips, fully replaced
            notifyDataSetChanged()
        }

        fun select(index: Int) {
            if (index == selected) return
            val old = selected
            selected = index
            if (old >= 0) notifyItemChanged(old)
            notifyItemChanged(index)
        }

        override fun getItemCount() = labels.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(parent).apply {
            itemView.setOnFocusChangeListener { _, hasFocus ->
                val p = bindingAdapterPosition
                if (hasFocus && p != RecyclerView.NO_POSITION) onSelected(p)
            }
            itemView.setOnClickListener {
                val p = bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) onSelected(p)
            }
            itemView.setOnKeyListener { v, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
                    v.performClick()
                    true
                } else {
                    false
                }
            }
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            holder.chip.text = labels[position]
            holder.chip.isActivated = position == selected
        }
    }

    private companion object {
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM yyyy")
    }
}
