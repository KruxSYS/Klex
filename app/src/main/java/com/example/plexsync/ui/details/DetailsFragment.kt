package com.example.plexsync.ui.details

import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.ImageView
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.example.plexsync.PlexEpisode
import com.example.plexsync.PlexItem
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexSeason
import com.example.plexsync.PlexThumbs
import com.example.plexsync.R
import com.example.plexsync.applyFocusScale
import com.example.plexsync.clickOnDpadCenter
import com.example.plexsync.loadPlexImage
import com.example.plexsync.ui.BackAwareScreen
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.PlaybackAwareScreen
import com.example.plexsync.ui.ResizeAwareScreen
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.playPartlyWatched
import com.example.plexsync.ui.common.tuneForCardGrid
import com.example.plexsync.ui.common.SelectedFocusRecyclerView
import com.example.plexsync.ui.common.TvGridLayoutManager
import com.example.plexsync.ui.common.formatClock
import com.example.plexsync.ui.common.formatRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A movie (Resume / Play from start) or a show (season chips + an episode grid, focused on what to
 * watch next). Opening an episode or season shows its show with that episode/season selected.
 *
 * While a show's seasons or episodes have focus the header shrinks to the title, so the grid gets
 * the screen. BACK steps out one level: episode -> season chips -> Play -> leave.
 */
class DetailsFragment : Fragment(), PlaybackAwareScreen, BackAwareScreen, ResizeAwareScreen {

    companion object {
        private const val ARG_KEY = "key"               // movie or show ratingKey
        private const val ARG_KIND = "kind"             // "movie" or "show"
        private const val ARG_SEASON = "focusSeason"
        private const val ARG_EPISODE = "focusEpisode"


        fun forItem(item: PlexItem): DetailsFragment {
            val args = when (item.type) {
                "episode" -> bundleOf(
                    ARG_KEY to (item.grandparentRatingKey ?: item.ratingKey), ARG_KIND to "show",
                    ARG_SEASON to item.parentRatingKey, ARG_EPISODE to item.ratingKey
                )
                "season" -> bundleOf(ARG_KEY to (item.parentRatingKey ?: item.ratingKey), ARG_KIND to "show", ARG_SEASON to item.ratingKey)
                "show" -> bundleOf(ARG_KEY to item.ratingKey, ARG_KIND to "show")
                else -> bundleOf(ARG_KEY to item.ratingKey, ARG_KIND to "movie")
            }
            return DetailsFragment().apply { arguments = args }
        }

        /** Resume from here, or null when there's nothing worth resuming (webui resumeStartMs). */
        fun resumePoint(offsetMs: Long, durationMs: Long?): Long? {
            if (offsetMs <= 30_000L) return null
            if (durationMs != null && durationMs > 0 && offsetMs >= durationMs * 0.95) return null
            return offsetMs
        }
    }

    private val key get() = requireArguments().getString(ARG_KEY)!!
    private val isShow get() = requireArguments().getString(ARG_KIND) == "show"

    private lateinit var backdrop: ImageView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var summary: TextView
    private lateinit var actions: View
    private lateinit var btnPrimary: TextView
    private lateinit var btnSecondary: TextView
    private lateinit var note: TextView
    private lateinit var status: TextView
    private lateinit var seasonChips: SelectedFocusRecyclerView
    private lateinit var episodesFrame: View
    private lateinit var episodesList: RecyclerView
    private lateinit var episodeInfo: TextView
    private lateinit var episodeLayout: TvGridLayoutManager
    private lateinit var chipAdapter: SeasonChipAdapter
    private lateinit var episodeAdapter: EpisodeAdapter

    private var itemMeta: PlexPlaybackMeta? = null
    private var seasons: List<PlexSeason> = emptyList()
    private val episodesBySeason = HashMap<String, List<PlexEpisode>>()
    private var seasonJob: Job? = null
    private var pendingFocusEpisode: String? = null
    private var headerCollapsed = false
    /** The season whose episodes are in the grid. */
    private var shownSeasonKey: String? = null

    /** Shrinks the header while the seasons/episodes have focus, restores it on the buttons. */
    private val focusListener = ViewTreeObserver.OnGlobalFocusChangeListener { _, newFocus ->
        if (!isShow || newFocus == null || view == null) return@OnGlobalFocusChangeListener
        when {
            isInside(newFocus, seasonChips) || isInside(newFocus, episodesList) -> setHeaderCollapsed(true)
            isInside(newFocus, actions) -> setHeaderCollapsed(false)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_details, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        backdrop = view.findViewById(R.id.backdrop)
        title = view.findViewById(R.id.detailsTitle)
        meta = view.findViewById(R.id.detailsMeta)
        summary = view.findViewById(R.id.detailsSummary)
        actions = view.findViewById(R.id.detailsActions)
        btnPrimary = view.findViewById(R.id.btnPrimary)
        btnSecondary = view.findViewById(R.id.btnSecondary)
        note = view.findViewById(R.id.detailsNote)
        status = view.findViewById(R.id.detailsStatus)
        seasonChips = view.findViewById(R.id.seasonChips)
        episodesFrame = view.findViewById(R.id.episodesFrame)
        episodesList = view.findViewById(R.id.episodes)
        episodeInfo = view.findViewById(R.id.episodeInfo)

        for (b in listOf(btnPrimary, btnSecondary)) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }

        chipAdapter = SeasonChipAdapter(
            onSelected = { index -> selectSeason(index, focusEpisodes = false) },
            onUp = ::focusPlay
        )
        seasonChips.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        seasonChips.adapter = chipAdapter
        seasonChips.itemAnimator = null
        // Entering the chips from Play or the episodes lands on the season being shown.
        seasonChips.selectedPosition = { chipAdapter.selectedIndex }

        episodeAdapter = EpisodeAdapter(
            server = { browseHost.server },
            onClick = ::onEpisodeClicked,
            onFocused = ::renderEpisodeInfo
        )
        episodeLayout = TvGridLayoutManager(requireContext(), resources.getInteger(R.integer.episode_columns_min))
        episodesList.layoutManager = episodeLayout
        episodesList.adapter = episodeAdapter
        episodesList.itemAnimator = null
        episodesList.tuneForCardGrid()
        episodesList.doOnLayout { applyEpisodeColumns() }

        // The global focus listener lives on the window's observer, so it follows the view's attachment.
        // ✅ The fragment's view is already attached when onViewCreated runs, so the attach callback
        // alone never fired and the header never shrank.
        if (view.isAttachedToWindow) view.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = v.viewTreeObserver.addOnGlobalFocusChangeListener(focusListener)
            override fun onViewDetachedFromWindow(v: View) = v.viewTreeObserver.removeOnGlobalFocusChangeListener(focusListener)
        })

        pendingFocusEpisode = requireArguments().getString(ARG_EPISODE)
        btnPrimary.visibility = View.INVISIBLE
        status.text = "Loading…"
        load(initial = true)
    }

    override fun onPlaybackStopped(lastRatingKey: String?) {
        // Progress and watched state changed: reload, then land on the episode that just played.
        if (isShow && lastRatingKey != null) pendingFocusEpisode = lastRatingKey
        episodesBySeason.clear()
        load(initial = false)
    }

    /** BACK from an episode goes to the season chips, from the chips to Play; then the screen closes. */
    override fun onBackPressed(): Boolean {
        if (!isShow) return false
        val focus = view?.findFocus() ?: return false
        return when {
            isInside(focus, episodesList) -> focusSelectedSeason()
            isInside(focus, seasonChips) -> focusPlay()
            else -> false
        }
    }

    // ------------------- loading -------------------

    private fun load(initial: Boolean) {
        val server = browseHost.server ?: return
        val api = browseHost.api
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val m = withContext(Dispatchers.IO) { api.fetchPlaybackMeta(server.baseUrl, server.accessToken, key) }
                itemMeta = m
                renderHeader(m)

                if (!isShow) {
                    status.text = ""
                    renderMovieActions(m)
                    if (initial) btnPrimary.post { btnPrimary.requestFocus() }
                    return@launch
                }

                seasons = withContext(Dispatchers.IO) { api.fetchSeasons(server.baseUrl, server.accessToken, key) }
                if (seasons.isEmpty()) {
                    status.text = "No episodes"
                    return@launch
                }
                status.text = ""
                seasonChips.visibility = View.VISIBLE
                episodesFrame.visibility = View.VISIBLE
                episodeInfo.visibility = if (resources.getBoolean(R.bool.episode_info_line)) View.VISIBLE else View.GONE

                // Which season to show: the requested one, the one holding the episode to refocus,
                // or the first with something unwatched.
                val focusKey = pendingFocusEpisode
                val seasonIndex = pickSeasonIndex(focusKey)
                chipAdapter.submit(seasons, seasonIndex)
                // The selected chip must be laid out to take focus when the row is entered.
                seasonChips.scrollToPosition(seasonIndex)
                selectSeason(seasonIndex, focusEpisodes = focusKey != null || !initial, force = true)
                if (initial && focusKey == null) btnPrimary.post { btnPrimary.requestFocus() }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexDetails", "Details load failed", t)
                status.text = "Couldn't load: ${t.message ?: "error"}"
            }
        }
    }

    private suspend fun pickSeasonIndex(focusEpisodeKey: String?): Int {
        requireArguments().getString(ARG_SEASON)?.let { sk ->
            if (focusEpisodeKey == null || focusEpisodeKey == requireArguments().getString(ARG_EPISODE)) {
                seasons.indexOfFirst { it.ratingKey == sk }.takeIf { it >= 0 }?.let { return it }
            }
        }
        if (focusEpisodeKey != null) {
            val server = browseHost.server
            if (server != null) {
                // The episode that just played may be in another season (auto-advance).
                val parent = runCatching {
                    withContext(Dispatchers.IO) { browseHost.api.fetchPlaybackMeta(server.baseUrl, server.accessToken, focusEpisodeKey) }
                }.getOrNull()?.parentRatingKey
                seasons.indexOfFirst { it.ratingKey == parent }.takeIf { it >= 0 }?.let { return it }
            }
        }
        val regular = seasons.withIndex().filter { (it.value.index ?: 1) > 0 }
        return (regular.firstOrNull { (_, s) -> (s.viewedLeafCount ?: 0) < (s.leafCount ?: 1) } ?: regular.firstOrNull())?.index ?: 0
    }

    /** Show [index]'s episodes; [force] rebuilds the grid even when that season is already shown. */
    /** The window changed shape: the episode grid fits a different number of columns. */
    override fun onScreenResized() {
        if (view == null) return
        applyEpisodeColumns()
    }

    /** ✅ Card width and the column range come from resources: a phone fits 2-3 of these, a TV 4-7. */
    private fun applyEpisodeColumns() {
        val card = resources.getDimensionPixelSize(R.dimen.episode_card_min_width) +
                resources.getDimensionPixelSize(R.dimen.item_gap)
        val space = episodesList.width - episodesList.paddingStart - episodesList.paddingEnd
        if (space <= 0) return
        val min = resources.getInteger(R.integer.episode_columns_min)
        val max = resources.getInteger(R.integer.episode_columns_max)
        episodeLayout.spanCount = (space / card).coerceIn(min, max)
    }

    private fun selectSeason(index: Int, focusEpisodes: Boolean, force: Boolean = false) {
        val season = seasons.getOrNull(index) ?: return
        chipAdapter.select(index)
        // ✅ Focusing the chip of the season already on screen must not rebuild the grid. Android
        // refocuses that chip when the grid recycles the focused card mid-layout, and rebuilding
        // the grid from inside its own layout crashed.
        if (!force && season.ratingKey == shownSeasonKey) return

        val cached = episodesBySeason[season.ratingKey]
        if (cached != null) {
            showEpisodes(season.ratingKey, cached, focusEpisodes)
            return
        }

        val server = browseHost.server ?: return
        seasonJob?.cancel()
        seasonJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val eps = withContext(Dispatchers.IO) {
                    browseHost.api.fetchEpisodes(server.baseUrl, server.accessToken, season.ratingKey)
                }
                episodesBySeason[season.ratingKey] = eps
                if (chipAdapter.selectedIndex == index) showEpisodes(season.ratingKey, eps, focusEpisodes)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = "Couldn't load episodes"
            }
        }
    }

    private fun showEpisodes(seasonKey: String, eps: List<PlexEpisode>, focusEpisodes: Boolean) {
        // A focus change can arrive while the grid is laying out; its data can only change afterwards.
        if (episodesList.isComputingLayout) {
            episodesList.post { if (view != null) showEpisodes(seasonKey, eps, focusEpisodes) }
            return
        }
        shownSeasonKey = seasonKey
        episodeAdapter.submit(eps)
        renderShowActions(eps)

        val focusKey = pendingFocusEpisode
        val pos = focusKey?.let { k -> eps.indexOfFirst { it.ratingKey == k } }?.takeIf { it >= 0 }
        if (pos != null) pendingFocusEpisode = null
        (pos?.let { eps[it] } ?: nextToWatch(eps))?.let(::renderEpisodeInfo) ?: run { episodeInfo.text = "" }
        episodesList.scrollToPosition(pos ?: 0)
        if (pos != null || (focusEpisodes && focusKey != null)) {
            episodesList.post { episodesList.findViewHolderForAdapterPosition(pos ?: 0)?.itemView?.requestFocus() }
        }
    }

    // ------------------- focus -------------------

    /** From the seasons: bring the header back and focus Play. */
    private fun focusPlay(): Boolean {
        setHeaderCollapsed(false)
        if (btnPrimary.visibility != View.VISIBLE) return false
        // Posted: the buttons were just shown again and need a layout pass before taking focus.
        btnPrimary.post { btnPrimary.requestFocus() }
        return true
    }

    /** From the episodes: back to the selected season chip, with the grid back at the top. */
    private fun focusSelectedSeason(): Boolean {
        val index = chipAdapter.selectedIndex.takeIf { it >= 0 } ?: return false
        val chip = seasonChips.findViewHolderForAdapterPosition(index)?.itemView
        if (chip == null || !chip.requestFocus()) {
            seasonChips.scrollToPosition(index)
            seasonChips.post { seasonChips.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
        }
        episodesList.scrollToPosition(0)
        return true
    }

    private fun setHeaderCollapsed(collapsed: Boolean) {
        if (collapsed == headerCollapsed) return
        headerCollapsed = collapsed
        // ✅ From resources, not hardcoded sp: the expanded size differs per device class, and a flat
        // 34f would have made a phone's "collapsed" title bigger than its expanded one.
        title.setTextSize(
            TypedValue.COMPLEX_UNIT_PX,
            resources.getDimension(if (collapsed) R.dimen.text_display_collapsed else R.dimen.text_display)
        )
        val visibility = if (collapsed) View.GONE else View.VISIBLE
        meta.visibility = visibility
        summary.visibility = visibility
        actions.visibility = visibility
        note.visibility = if (!collapsed && browseHost.isRoomClient) View.VISIBLE else View.GONE
    }

    private fun isInside(child: View?, parent: View): Boolean {
        var v: View? = child
        while (v != null) {
            if (v === parent) return true
            v = v.parent as? View
        }
        return false
    }

    // ------------------- rendering -------------------

    private fun renderHeader(m: PlexPlaybackMeta) {
        title.text = m.title
        summary.text = m.summary ?: ""
        meta.text = listOfNotNull(
            m.year?.toString(),
            m.durationMs?.takeIf { !isShow }?.let { formatRuntime(it) },
            m.contentRating,
            m.rating?.let { "★ %.1f".format(it) },
            m.videoResolution?.let { if (it.all(Char::isDigit)) "${it}p" else it.uppercase() }
        ).joinToString("  ·  ")

        backdrop.loadPlexImage(browseHost.server, m.art ?: m.thumb, 1280, 720)

        val client = browseHost.isRoomClient
        note.visibility = if (client && !headerCollapsed) View.VISIBLE else View.GONE
        note.text = "You're in a room: the host picks what plays"
    }

    /** The focused (or next) episode under the grid: code, title, runtime, then its summary. */
    private fun renderEpisodeInfo(e: PlexEpisode) {
        val code = listOfNotNull(e.seasonIndex?.let { "S$it" }, e.episodeIndex?.let { "E$it" }).joinToString(" ")
        val head = listOfNotNull(code.ifBlank { null }, e.title, e.durationMs?.let { formatRuntime(it) })
            .joinToString("  ·  ")
        episodeInfo.text = if (e.summary.isNullOrBlank()) head else "$head\n${e.summary}"
    }

    private fun renderMovieActions(m: PlexPlaybackMeta) {
        val resume = resumePoint(m.viewOffsetMs ?: 0L, m.durationMs)
        btnPrimary.visibility = View.VISIBLE
        if (resume != null) {
            btnPrimary.text = "Resume from ${formatClock(resume)}"
            btnPrimary.setOnClickListener { play(m.ratingKey, resume) }
            btnSecondary.visibility = View.VISIBLE
            btnSecondary.text = "Play from start"
            btnSecondary.setOnClickListener { play(m.ratingKey, 0L) }
        } else {
            btnPrimary.text = "Play"
            btnPrimary.setOnClickListener { play(m.ratingKey, 0L) }
            btnSecondary.visibility = View.GONE
        }
    }

    private fun nextToWatch(eps: List<PlexEpisode>): PlexEpisode? =
        eps.firstOrNull { it.progress != null } ?: eps.firstOrNull { !it.isWatched } ?: eps.firstOrNull()

    /** For a show: play the next episode to watch in the season on screen. */
    private fun renderShowActions(eps: List<PlexEpisode>) {
        val next = nextToWatch(eps)
        if (next == null) {
            btnPrimary.visibility = View.INVISIBLE
            btnSecondary.visibility = View.GONE
            return
        }
        val code = listOfNotNull(next.seasonIndex?.let { "S$it" }, next.episodeIndex?.let { "E$it" }).joinToString(" ")
        val resume = resumePoint(next.viewOffsetMs, next.durationMs)

        btnPrimary.visibility = View.VISIBLE
        btnPrimary.text = if (resume != null) "Resume $code" else "Play $code"
        btnPrimary.setOnClickListener { play(next.ratingKey, resume ?: 0L) }

        btnSecondary.visibility = if (resume != null) View.VISIBLE else View.GONE
        btnSecondary.text = "From start"
        btnSecondary.setOnClickListener { play(next.ratingKey, 0L) }
    }

    private fun onEpisodeClicked(e: PlexEpisode) {
        val resume = resumePoint(e.viewOffsetMs, e.durationMs)
        if (resume == null || browseHost.isRoomClient) {
            play(e.ratingKey, 0L)
            return
        }
        // Settings > Partly watched titles decides: ask (the default for episodes), resume or start over.
        browseHost.playPartlyWatched(e.title, e.ratingKey, resume, continueWatching = false) { play(e.ratingKey, it) }
    }

    private fun play(ratingKey: String, startMs: Long) {
        pendingFocusEpisode = null
        browseHost.play(ratingKey, startMs)
    }
}
