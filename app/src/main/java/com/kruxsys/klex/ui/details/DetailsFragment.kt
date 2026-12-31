package com.kruxsys.klex.ui.details

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexDetailsParser
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexExtra
import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.R
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.downloads.DownloadFormat
import com.kruxsys.klex.downloads.DownloadStatus
import com.kruxsys.klex.downloads.KlexDownloads
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.PageScreen
import com.kruxsys.klex.ui.ResizeAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.RowLayoutManager
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.SelectedFocusRecyclerView
import com.kruxsys.klex.ui.common.formatClock
import com.kruxsys.klex.ui.common.formatRuntime
import com.kruxsys.klex.ui.common.startOnKeyline
import com.kruxsys.klex.ui.common.playPartlyWatched
import com.kruxsys.klex.merge.CopyChooser
import com.kruxsys.klex.merge.MediaMerge
import com.kruxsys.klex.merge.MergeKeys
import com.kruxsys.klex.sources.MergedLibraryApi
import kotlinx.coroutines.coroutineScope
import com.kruxsys.klex.merge.CopyLines
import kotlinx.coroutines.withTimeoutOrNull
import com.kruxsys.klex.ui.home.HubRow
import com.kruxsys.klex.ui.home.HubRowAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A movie or show as one vertical page (detailsPage, a ConcatAdapter):
 *  header (title, meta, ratings, tagline, summary, credits, progress, buttons)
 *  → season chips → episodes (shows) → Cast & Crew → Extras → one row per Plex related hub.
 * Opening an episode or season shows its show with that episode/season selected.
 *
 * The header renders as soon as the metadata arrives; extras and related hubs load in parallel and
 * fill in below without touching focus (a failure only hides that row, logged under PlexDetails).
 * Focus moves scroll the page (DetailsPageLayoutManager): into the chips, episodes or rows the header
 * scrolls away and compactTitle keeps the title at the top.
 *
 * BACK steps out one level: rows → episodes (show) or Play → season chips → Play → leave.
 */
class DetailsFragment : Fragment(), PlaybackAwareScreen, BackAwareScreen, ResizeAwareScreen, PageScreen {

    override val barTitle: CharSequence? get() = details?.title
    override val showsBarTitle: Boolean get() = headingGone

    companion object {
        private const val TAG = "PlexDetails"
        private const val ARG_KEY = "key"               // movie or show ratingKey
        private const val ARG_KIND = "kind"             // "movie" or "show"
        private const val ARG_SEASON = "focusSeason"
        private const val ARG_EPISODE = "focusEpisode"
        private const val ARG_SERVER = "server"         // the item's server (several sources); null = current
        private const val ARG_COPY_SERVERS = "copyServers" // a merged title's other copies: their servers…
        private const val ARG_COPY_KEYS = "copyKeys"       // …and the keys their pages open
        private const val ARG_STATE_OFFSET = "mergedOffset" // a merged movie's newest progress (any copy)
        private const val ARG_STATE_VIEWS = "mergedViews"
        private const val EXTRAS_ROW = "extras"

        /**
         * Plex Pass online extras (Part key /services/iva/...) are offered like local ones as long as
         * they play through the normal path.
         */
        private const val OFFER_ONLINE_EXTRAS = true
        private const val COPY_TIMEOUT_MS = 8_000L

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
            args.putString(ARG_SERVER, item.serverId)
            // A title on several servers: the other copies (for "Available on") and the newest state.
            val copies = item.copies.filter { !it.serverId.isNullOrBlank() }
            if (copies.isNotEmpty()) {
                args.putStringArrayList(ARG_COPY_SERVERS, ArrayList(copies.map { it.serverId!! }))
                args.putStringArrayList(ARG_COPY_KEYS, ArrayList(copies.map(::pageKeyOf)))
                if (item.type == "movie") {
                    args.putLong(ARG_STATE_OFFSET, item.viewOffsetMs)
                    args.putInt(ARG_STATE_VIEWS, item.viewCount)
                }
            }
            return DetailsFragment().apply { arguments = args }
        }

        /** The key a copy's Details page opens: an episode's or season's show, else the item. */
        private fun pageKeyOf(item: PlexItem): String = when (item.type) {
            "episode" -> item.grandparentRatingKey ?: item.ratingKey
            "season" -> item.parentRatingKey ?: item.ratingKey
            else -> item.ratingKey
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

    /** The page's server: the item's own (several sources are signed in), else the current one. */
    private val pageServer get() = browseHost.serverById(requireArguments().getString(ARG_SERVER))

    // ------------------- copies (a title on several servers) -------------------

    private data class Copy(val serverId: String, val key: String)

    /**
     * The other copies of this title: given by a merged card, else looked up on the other sources
     * ([findCopies]); empty for a title on one server.
     */
    private var otherCopies: List<Copy> = emptyList()
    private var copiesFromArgs = false

    private fun readCopyArgs() {
        if (copiesFromArgs) return
        copiesFromArgs = true
        val servers = requireArguments().getStringArrayList(ARG_COPY_SERVERS).orEmpty()
        val keys = requireArguments().getStringArrayList(ARG_COPY_KEYS).orEmpty()
        otherCopies = servers.zip(keys).map { (s, k) -> Copy(s, k) }
    }
    private val pageCopy get() = Copy(pageServer?.clientIdentifier.orEmpty(), key)

    /** Each copy's details, once read (a copy that didn't answer is missing). */
    private var copyDetails: Map<Copy, PlexDetails> = emptyMap()
    private var copiesLoaded = false

    /** A movie: the copy Play uses (Settings › Preferred source, else the best quality; or the one picked). */
    private var activeCopy: Copy? = null

    /** The copy that was played from this page: its progress is the one to show. */
    private var playedCopy: Copy? = null

    private lateinit var backdrop: ImageView
    private lateinit var pageDim: View
    private lateinit var compactTitle: TextView
    private lateinit var page: RecyclerView
    private lateinit var pageLayout: DetailsPageLayoutManager

    private lateinit var headerAdapter: SingleViewAdapter
    private lateinit var chipsRow: SingleViewAdapter
    private lateinit var chipAdapter: SeasonChipAdapter
    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var infoRow: SingleViewAdapter
    private lateinit var castAdapter: CastRowAdapter
    private lateinit var rowsAdapter: HubRowAdapter

    private var details: PlexDetails? = null
    private var statusText: String? = null

    /** [statusText] is a load error: the header offers Retry. */
    private var statusIsError = false
    private var extras: List<PlexExtra> = emptyList()
    private var related: List<PlexHub> = emptyList()
    private var seasons: List<PlexSeason> = emptyList()
    private val episodesBySeason = HashMap<String, List<PlexEpisode>>()
    private var seasonJob: Job? = null
    private var pendingFocusEpisode: String? = null
    /** The season whose episodes are on the page. */
    private var shownSeasonKey: String? = null
    /** The episode the Play button starts (shows). */
    private var nextEpisode: PlexEpisode? = null
    /** Index of the last focused episode, for BACK from the rows. */
    private var lastEpisodeIndex = RecyclerView.NO_POSITION
    private var episodeInfoText: CharSequence = ""

    /** The chosen season's episodes couldn't be loaded: what to say and what Retry does. */
    private var seasonError: Pair<String, () -> Unit>? = null
    private lateinit var seasonStatusRow: SingleViewAdapter

    /** A merged movie's progress and play count, from the copy watched last; null = the page's own. */
    private var mergedState: Pair<Long, Int>? = null
    private var wantPrimaryFocus = true
    /** The heading has scrolled away: compactTitle on TV and the app bar on touch hold the title. */
    private var headingGone = false
    private var watchedBusy = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_details, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        backdrop = view.findViewById(R.id.backdrop)
        pageDim = view.findViewById(R.id.pageDim)
        compactTitle = view.findViewById(R.id.compactTitle)
        page = view.findViewById(R.id.detailsPage)

        headerAdapter = SingleViewAdapter(R.layout.item_details_header, 1, ::setupHeader, ::bindHeader)
        chipAdapter = SeasonChipAdapter(
            onSelected = { index -> selectSeason(index, focusEpisodes = false) },
            onUp = ::focusPlay
        )
        chipsRow = SingleViewAdapter(R.layout.item_details_chips, 2, ::setupChips, ::bindChips)
        episodeAdapter = EpisodeAdapter(
            server = { pageServer },
            onClick = ::onEpisodeClicked,
            onFocused = { e ->
                lastEpisodeIndex = episodeAdapter.episodes.indexOf(e)
                renderEpisodeInfo(e)
            }
        )
        episodeAdapter.downloadBadge = { e -> if (pageServer?.isPlex != true) null else DownloadFormat.badge(downloadStatuses[e.ratingKey]) }
        infoRow = SingleViewAdapter(R.layout.item_details_episode_info, 3, onBind = { (it as TextView).text = episodeInfoText })
        seasonStatusRow = SingleViewAdapter(R.layout.item_details_season_status, 6, onBind = { row ->
            val status = row.findViewById<StatusView>(R.id.seasonStatus)
            val error = seasonError
            if (error == null) status.text = "" else status.showError(error.first, takeFocus = false) { error.second() }
        })
        castAdapter = CastRowAdapter({ pageServer }, getString(R.string.details_cast), ::onPersonClicked)
        val cardSize = browseHost.prefs.cardSize
        rowsAdapter = HubRowAdapter(
            server = { pageServer },
            onItemClick = ::onRowItemClicked,
            scale = { CardSizes.scale(cardSize) }
        )

        pageLayout = DetailsPageLayoutManager(
            requireContext(),
            resources.getInteger(R.integer.episode_columns_min),
            gridStart = ::gridStart,
            gridEnd = { gridStart() + episodeAdapter.itemCount },
            keylinePx = resources.getDimensionPixelSize(R.dimen.details_keyline),
            upFromGrid = {
                chipsRow.current?.findViewById<RecyclerView>(R.id.seasonChips)
                    ?.findViewHolderForAdapterPosition(chipAdapter.selectedIndex)?.itemView
            }
        )
        page.layoutManager = pageLayout
        page.itemAnimator = null
        page.adapter = ConcatAdapter(headerAdapter, chipsRow, episodeAdapter, seasonStatusRow, infoRow, castAdapter, rowsAdapter)
        page.addItemDecoration(EpisodeGridInset(
            stillPx = resources.getDimensionPixelSize(R.dimen.episode_still_inset),
            // The last picture ends as far from the edge as the first one starts: a card on touch has room for the
            // focus ring and the gap to the next card beside its picture (a TV row has neither).
            endPx = resources.getDimensionPixelSize(R.dimen.screen_padding_h) - if (DeviceProfile.isTouch(requireContext())) {
                resources.getDimensionPixelSize(R.dimen.episode_still_inset) + resources.getDimensionPixelSize(R.dimen.item_gap)
            } else 0
        ) { pos ->
            pos >= gridStart() && pos < gridStart() + episodeAdapter.itemCount
        })
        // The header and chips keep their state when scrolled off; keep a few extra holders bound.
        page.setItemViewCacheSize(6)
        page.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) = updateScrollChrome()
        })
        pageLayout.fit = ::applyEpisodeColumns

        headerAdapter.setShown(true)
        pendingFocusEpisode = requireArguments().getString(ARG_EPISODE)
        statusText = "Loading…"
        load(initial = true)
    }

    override fun onPlaybackStopped(lastRatingKey: String?) {
        // Progress and watched state changed: reload the header (in place) and, for a show, the
        // episodes, landing on the one that just played. The rows stay as they are.
        if (view == null) return
        // An extra that played (Trailer, the Extras row) leaves focus where it was.
        if (isShow && lastRatingKey != null && extras.none { it.item.ratingKey == lastRatingKey }) {
            pendingFocusEpisode = lastRatingKey
        }
        // ✅ A merged movie: from now on the copy that played has the newest progress, not the card it was opened from.
        if (!isShow && extras.none { it.item.ratingKey == lastRatingKey }) playedCopy = activeCopy ?: pageCopy
        episodesBySeason.clear()
        load(initial = false)
    }

    /** rows → episodes (show) or Play; episodes → season chips; chips → Play; then the screen closes. */
    override fun onBackPressed(): Boolean {
        val focus = view?.findFocus() ?: return false
        return when (sectionOf(focus)) {
            Section.ROWS -> if (isShow && episodeAdapter.itemCount > 0) focusEpisode(currentEpisodeIndex()) else focusPlay()
            Section.EPISODES -> focusSelectedSeason()
            Section.CHIPS -> focusPlay()
            else -> false
        }
    }

    /**
     * Shown again after a Details pushed over this one closes (BACK from a related or cast card).
     * ✅ The activity puts focus back before this page has laid out again, so the layout manager's
     * focus scroll never runs and the restored row could sit half off screen. Line it up explicitly.
     */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && view != null) page.post { if (view != null) alignFocusedItem() }
    }

    /** Scroll the page so the item holding focus sits where focus moves would have put it. */
    private fun alignFocusedItem() {
        val focus = page.findFocus() ?: return
        val holder = page.findContainingViewHolder(focus) ?: return
        val item = holder.itemView
        val keyline = resources.getDimensionPixelSize(R.dimen.details_keyline)
        val dy = when (sectionOf(focus)) {
            Section.HEADER -> item.top - page.paddingTop
            Section.EPISODES -> when {
                item.top < keyline -> item.top - keyline
                item.bottom > page.height - page.paddingBottom -> item.bottom - (page.height - page.paddingBottom)
                else -> 0
            }
            else -> item.top - keyline
        }
        if (dy != 0) page.scrollBy(0, dy)
        if (!focus.hasFocus()) focus.requestFocus()
    }

    override fun onScreenResized() {
        val root = view as? ViewGroup ?: return
        // ✅ The activity isn't recreated when a phone is turned, and the portrait page kept its picture band and the
        // gap above the title: Play was off the first screen. Only those two differ, so the page keeps its place.
        val old = root.findViewById<View>(R.id.backdropLayer)
        val at = root.indexOfChild(old)
        root.removeView(old)
        root.addView(layoutInflater.inflate(R.layout.view_details_backdrop, root, false), at)
        backdrop = root.findViewById(R.id.backdrop)
        showBackdrop()
        headerAdapter.notifyItemChanged(0)
    }

    private fun showBackdrop() {
        val d = details ?: return
        backdrop.loadPlexImage(pageServer, d.art ?: d.thumb, 1280, 720)
    }

    // ------------------- page structure -------------------

    private enum class Section { HEADER, CHIPS, EPISODES, ROWS }

    private fun gridStart() = headerAdapter.itemCount + chipsRow.itemCount

    private fun sectionOf(focus: View): Section? {
        val holder = page.findContainingViewHolder(focus) ?: return null
        val pos = holder.absoluteAdapterPosition.takeIf { it != RecyclerView.NO_POSITION } ?: holder.layoutPosition
        val start = gridStart()
        return when {
            pos < headerAdapter.itemCount -> Section.HEADER
            pos < start -> Section.CHIPS
            pos < start + episodeAdapter.itemCount -> Section.EPISODES
            else -> Section.ROWS
        }
    }

    /** ✅ Card width and the column range come from resources: a phone fits 2-3 episodes, a TV one row each. */
    private fun applyEpisodeColumns() {
        val card = resources.getDimensionPixelSize(R.dimen.episode_card_min_width) +
                resources.getDimensionPixelSize(R.dimen.item_gap)
        val space = pageLayout.width - page.paddingStart - resources.getDimensionPixelSize(R.dimen.screen_padding_h)
        if (space <= 0) return
        val min = resources.getInteger(R.integer.episode_columns_min)
        val max = resources.getInteger(R.integer.episode_columns_max)
        val columns = (space / card).coerceIn(min, max)
        if (pageLayout.spanCount != columns) pageLayout.spanCount = columns
    }

    /** The compact title fades in once the header's title has scrolled away; the backdrop darkens. */
    private fun updateScrollChrome() {
        val header = page.findViewHolderForAdapterPosition(0)?.itemView?.takeIf { headerAdapter.shown }
        val title = header?.findViewById<View>(R.id.detailsTitle)
        val collapsed = header == null || title == null || header.top + title.bottom < page.paddingTop + title.height / 3
        if (collapsed != headingGone) {
            headingGone = collapsed
            compactTitle.animate().alpha(if (collapsed) 1f else 0f).setDuration(150).start()
            browseHost.barChanged()
        }
        pageDim.alpha = if (header == null) 1f else (-header.top.toFloat() / header.height.coerceAtLeast(1)).coerceIn(0f, 1f)
    }

    // ------------------- loading -------------------

    private fun load(initial: Boolean) {
        val server = pageServer ?: return
        val api = browseHost.api
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) { api.fetchDetails(server.baseUrl, server.accessToken, key) }
                // A merged movie shows the progress of the copy watched last (whichever server that was).
                val args = requireArguments()
                val played = playedCopy
                if (played != null) {
                    val state = if (played == pageCopy) fetched else fetchCopy(played)
                    if (state != null && args.containsKey(ARG_COPY_KEYS)) {
                        args.putLong(ARG_STATE_OFFSET, state.viewOffsetMs)
                        args.putInt(ARG_STATE_VIEWS, state.viewCount)
                    }
                    if (state != null) mergedState = state.viewOffsetMs to state.viewCount
                } else if (args.containsKey(ARG_STATE_OFFSET)) {
                    mergedState = args.getLong(ARG_STATE_OFFSET) to args.getInt(ARG_STATE_VIEWS)
                }
                val merged = mergedState
                val d = if (!fetched.isShow && merged != null) fetched.copy(viewOffsetMs = merged.first, viewCount = merged.second) else fetched
                details = d
                readCopyArgs()
                if (!copiesLoaded) {
                    if (otherCopies.isNotEmpty()) loadCopies(fetched)
                    else if (browseHost.sourceStates.count { it.ready } > 1) findCopies(fetched)
                }
                statusText = null
                statusIsError = false
                compactTitle.text = d.title
                browseHost.barChanged()
                if (initial) {
                    showBackdrop()
                    castAdapter.submit(DetailsFormat.castAndCrew(d.roles, d.directors, d.writers))
                    loadExtras()
                    loadRelated()
                }
                headerAdapter.refresh()
                if (!isShow) return@launch

                seasons = withContext(Dispatchers.IO) { api.fetchSeasons(server.baseUrl, server.accessToken, key) }
                if (seasons.isEmpty()) {
                    statusText = "No episodes"
                    headerAdapter.refresh()
                    return@launch
                }
                // Which season to show: the requested one, the one holding the episode to refocus,
                // or the first with something unwatched.
                val focusKey = pendingFocusEpisode
                val seasonIndex = pickSeasonIndex(focusKey)
                chipAdapter.submit(seasons, seasonIndex)
                chipsRow.setShown(true)
                infoRow.setShown(resources.getBoolean(R.bool.episode_info_line))
                // The selected chip must be laid out to take focus when the row is entered.
                chipsRow.current?.findViewById<RecyclerView>(R.id.seasonChips)?.scrollToPosition(seasonIndex)
                selectSeason(seasonIndex, focusEpisodes = focusKey != null || !initial, force = true)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Details load failed", t)
                statusText = "Couldn't load: ${ErrorText.describe(t)}"
                statusIsError = true
                headerAdapter.refresh()
            }
        }
    }

    private fun loadExtras() {
        val server = pageServer ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val all = withContext(Dispatchers.IO) { browseHost.api.fetchExtras(server.baseUrl, server.accessToken, key) }
                extras = all.filter { OFFER_ONLINE_EXTRAS || !it.isOnline }
                Log.i(TAG, "Extras for $key: ${all.size} (${all.count { it.isOnline }} online), offered ${extras.size}")
                headerAdapter.refresh() // the Trailer button
                submitRows()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Extras for $key failed", t)
            }
        }
    }

    /** `/related` hubs (or `/similar`); hubs Plex cut short are fetched in full, each on its own. */
    private fun loadRelated() {
        val server = pageServer ?: return
        val api = browseHost.api
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val hubs = withContext(Dispatchers.IO) { api.fetchRelated(server.baseUrl, server.accessToken, key) }
                related = hubs
                submitRows()
                Log.i(TAG, "Related for $key: ${hubs.joinToString { "'${it.title}' (${it.items.size}${if (it.more) "+" else ""})" }}")
                if (hubs.none(PlexDetailsParser::needsMore)) return@launch
                related = withContext(Dispatchers.IO) {
                    hubs.map { hub ->
                        async {
                            if (!PlexDetailsParser.needsMore(hub)) return@async hub
                            try {
                                val full = api.fetchHubItems(server.baseUrl, server.accessToken, hub.key!!, 0, PlexDetailsParser.MAX_HUB_ITEMS).items
                                PlexDetailsParser.withMore(hub, full)
                            } catch (c: CancellationException) {
                                throw c
                            } catch (t: Throwable) {
                                Log.w(TAG, "Hub '${hub.title}' in full failed; keeping its ${hub.items.size} items", t)
                                hub
                            }
                        }
                    }.awaitAll()
                }
                submitRows()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Related for $key failed", t)
            }
        }
    }

    /** Extras, then the related hubs in server order; an empty row isn't shown. */
    private fun submitRows() {
        val rows = ArrayList<HubRow>()
        if (extras.isNotEmpty()) {
            rows += HubRow(EXTRAS_ROW, getString(R.string.details_extras), extras.map { x ->
                x.item.copy(caption = DetailsFormat.join(DetailsFormat.extraKind(x.extraType, x.subtype), x.item.durationMs?.let(::formatClock)))
            }, wide = true)
        }
        related.forEachIndexed { i, hub ->
            rows += HubRow("related:${hub.identifier.ifEmpty { "$i" }}", hub.title, hub.items, wide = false)
        }
        rowsAdapter.submitList(rows)
    }

    private suspend fun pickSeasonIndex(focusEpisodeKey: String?): Int {
        requireArguments().getString(ARG_SEASON)?.let { sk ->
            if (focusEpisodeKey == null || focusEpisodeKey == requireArguments().getString(ARG_EPISODE)) {
                seasons.indexOfFirst { it.ratingKey == sk }.takeIf { it >= 0 }?.let { return it }
            }
        }
        if (focusEpisodeKey != null) {
            val server = pageServer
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

    /** Show [index]'s episodes; [force] rebuilds the list even when that season is already shown. */
    private fun selectSeason(index: Int, focusEpisodes: Boolean, force: Boolean = false) {
        val season = seasons.getOrNull(index) ?: return
        chipAdapter.select(index)
        // ✅ Focusing the chip of the season already on screen must not rebuild the list. Android
        // refocuses that chip when the page recycles the focused card mid-layout, and rebuilding
        // the list from inside its own layout crashed.
        if (!force && season.ratingKey == shownSeasonKey) return

        val cached = episodesBySeason[season.ratingKey]
        if (cached != null) {
            showEpisodes(season.ratingKey, cached, focusEpisodes)
            return
        }

        val server = pageServer ?: return
        seasonJob?.cancel()
        seasonJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val eps = withContext(Dispatchers.IO) {
                    val own = browseHost.api.fetchEpisodes(server.baseUrl, server.accessToken, season.ratingKey)
                    // A merged show: the same season on the other copies, for the newest state of each episode.
                    if (otherCopies.isEmpty()) own else MediaMerge.newestEpisodeStates(own, copyEpisodes(season.index))
                }
                episodesBySeason[season.ratingKey] = eps
                if (chipAdapter.selectedIndex == index) showEpisodes(season.ratingKey, eps, focusEpisodes)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Episodes of ${season.ratingKey} failed", t)
                // ✅ The season before used to stay on screen under this one's name.
                if (chipAdapter.selectedIndex == index) showSeasonError(season, index, "Couldn't load the episodes: ${ErrorText.describe(t)}")
            }
        }
    }

    /** [season]'s episodes couldn't be loaded: say so in their place. The focus stays on the season. */
    private fun showSeasonError(season: PlexSeason, index: Int, text: String) {
        if (page.isComputingLayout) {
            page.post { if (view != null) showSeasonError(season, index, text) }
            return
        }
        episodeAdapter.submit(emptyList())
        shownSeasonKey = null
        lastEpisodeIndex = RecyclerView.NO_POSITION
        nextEpisode = null
        episodeInfoText = ""
        infoRow.refresh()
        headerAdapter.refresh()
        seasonError = text to {
            seasonError = null
            focusSelectedSeason()
            seasonStatusRow.setShown(false)
            selectSeason(index, focusEpisodes = false, force = true)
        }
        seasonStatusRow.setShown(true)
        seasonStatusRow.refresh()
    }

    private fun showEpisodes(seasonKey: String, eps: List<PlexEpisode>, focusEpisodes: Boolean) {
        // A focus change can arrive while the page is laying out; its data can only change afterwards.
        if (page.isComputingLayout) {
            page.post { if (view != null) showEpisodes(seasonKey, eps, focusEpisodes) }
            return
        }
        seasonError = null
        seasonStatusRow.setShown(false)
        if (seasonKey == shownSeasonKey) episodeAdapter.refresh(eps) else episodeAdapter.submit(eps)
        shownSeasonKey = seasonKey
        lastEpisodeIndex = RecyclerView.NO_POSITION
        nextEpisode = nextToWatch(eps)
        headerAdapter.refresh()

        val focusKey = pendingFocusEpisode
        val pos = focusKey?.let { k -> eps.indexOfFirst { it.ratingKey == k } }?.takeIf { it >= 0 }
        if (pos != null) pendingFocusEpisode = null
        (pos?.let { eps[it] } ?: nextEpisode)?.let(::renderEpisodeInfo) ?: run {
            episodeInfoText = ""
            infoRow.refresh()
        }
        if (pos != null || (focusEpisodes && focusKey != null)) {
            wantPrimaryFocus = false
            focusEpisode(pos ?: 0)
        }
    }

    // ------------------- focus -------------------

    private fun currentEpisodeIndex(): Int =
        lastEpisodeIndex.takeIf { it in 0 until episodeAdapter.itemCount }
            ?: nextEpisode?.let { n -> episodeAdapter.episodes.indexOfFirst { it.ratingKey == n.ratingKey } }?.takeIf { it >= 0 }
            ?: 0

    /** Focus episode [index], laying it out first when it is off screen. */
    private fun focusEpisode(index: Int): Boolean {
        if (index !in 0 until episodeAdapter.itemCount) return false
        val position = gridStart() + index
        if (page.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() == true) return true
        page.scrollToPosition(position)
        page.post { if (view != null) page.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus() }
        return true
    }

    /** Back to the header: the first visible button (Play, normally). */
    private fun focusPlay(): Boolean {
        fun target(): View? {
            val header = headerAdapter.current ?: return null
            return listOf(R.id.btnPrimary, R.id.btnSecondary, R.id.btnTrailer, R.id.btnWatched)
                .map { header.findViewById<View>(it) }
                .firstOrNull { it.visibility == View.VISIBLE }
        }
        val now = target()
        if (now != null && now.requestFocus()) return true
        page.scrollToPosition(0)
        page.post { if (view != null) target()?.requestFocus() }
        return now != null || details != null
    }

    private fun seasonChipList(): RecyclerView? = chipsRow.current?.findViewById(R.id.seasonChips)

    /** From the episodes: back to the selected season chip. */
    private fun focusSelectedSeason(): Boolean {
        val index = chipAdapter.selectedIndex.takeIf { it >= 0 } ?: return false
        val chip = seasonChipList()?.findViewHolderForAdapterPosition(index)?.itemView
        if (chip != null && chip.requestFocus()) return true
        page.scrollToPosition(headerAdapter.itemCount)
        page.post {
            // Looked up again: the chips row may only now be laid out.
            val rv = seasonChipList() ?: return@post
            val v = rv.findViewHolderForAdapterPosition(index)?.itemView
            if (v == null || !v.requestFocus()) {
                rv.scrollToPosition(index)
                rv.post { rv.findViewHolderForAdapterPosition(index)?.itemView?.requestFocus() }
            }
        }
        return true
    }

    // ------------------- header -------------------

    private fun setupHeader(v: View) {
        for (id in listOf(R.id.btnPrimary, R.id.btnSecondary, R.id.btnTrailer, R.id.btnDownload, R.id.btnWatched)) {
            val b = v.findViewById<View>(id)
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }
        v.findViewById<View>(R.id.btnTrailer).setOnClickListener { trailer()?.let { play(it.item.ratingKey, 0L, extraTitle(it.item)) } }
        v.findViewById<View>(R.id.btnWatched).setOnClickListener { toggleWatched() }
        v.findViewById<View>(R.id.btnDownload).setOnClickListener { onDownloadClicked() }
        v.findViewById<View>(R.id.btnSources).apply {
            clickOnDpadCenter()
            applyFocusScale(1.04f)
        }
    }

    /**
     * A title opened from a row that only knew one copy (Continue Watching, search on one server, a
     * related row): the same title on every other source, by searching each for its name and keeping the
     * matches ([MergeKeys.same]: same kind, ids or title + year). Best-effort and quiet.
     */
    private fun findCopies(page: PlexDetails) {
        copiesLoaded = true
        val api = browseHost.api
        val pageId = pageServer?.clientIdentifier ?: return
        val me = PlexItem(ratingKey = key, title = page.title, type = page.type, year = page.year, serverId = pageId)
        val others = browseHost.sourceStates.filter { it.ready }.mapNotNull { it.server }
            .filter { it.clientIdentifier != pageId && it.clientIdentifier != MergedLibraryApi.SERVER_ID }
        viewLifecycleOwner.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                others.map { srv ->
                    async {
                        withTimeoutOrNull(COPY_TIMEOUT_MS) {
                            runCatching { api.search(srv.baseUrl, srv.accessToken, page.title, 20) }.getOrNull()
                        }.orEmpty().firstOrNull { MergeKeys.same(me, it.copy(serverId = it.serverId ?: srv.clientIdentifier)) }
                            ?.let { Copy(it.serverId ?: srv.clientIdentifier, it.ratingKey) }
                    }
                }.awaitAll().filterNotNull()
            }
            if (found.isEmpty() || view == null) return@launch
            otherCopies = found
            loadCopies(page)
            // A show: the season on screen again, its episodes now with the newest copy's state.
            if (page.isShow && chipAdapter.selectedIndex >= 0) {
                episodesBySeason.clear()
                selectSeason(chipAdapter.selectedIndex, focusEpisodes = false, force = true)
            }
        }
    }

    /** [c]'s own details, or null when its server doesn't answer in time. */
    private suspend fun fetchCopy(c: Copy): PlexDetails? = withContext(Dispatchers.IO) {
        val srv = browseHost.serverById(c.serverId)?.takeIf { it.clientIdentifier == c.serverId } ?: return@withContext null
        withTimeoutOrNull(COPY_TIMEOUT_MS) { runCatching { browseHost.api.fetchDetails(srv.baseUrl, srv.accessToken, c.key) }.getOrNull() }
    }

    /** Every copy's details at once (each within [COPY_TIMEOUT_MS]); then a movie's default copy. */
    private fun loadCopies(page: PlexDetails) {
        copiesLoaded = true
        viewLifecycleOwner.lifecycleScope.launch {
            val got = withContext(Dispatchers.IO) {
                otherCopies.map { c ->
                    async { fetchCopy(c)?.let { c to it } }
                }.awaitAll().filterNotNull().toMap()
            }
            copyDetails = got + (pageCopy to page)
            if (!page.isShow && activeCopy == null) activeCopy = defaultCopy()
            if (view != null) headerAdapter.refresh()
        }
    }

    /** Each other copy's seasons, read once. */
    private val copySeasons = java.util.concurrent.ConcurrentHashMap<Copy, List<PlexSeason>>()

    /** Season [index]'s episodes on every other copy that answers in time (blocking; Dispatchers.IO). */
    private suspend fun copyEpisodes(index: Int?): List<List<PlexEpisode>> = coroutineScope {
        if (index == null) return@coroutineScope emptyList()
        val api = browseHost.api
        otherCopies.map { c ->
            async {
                val srv = browseHost.serverById(c.serverId)?.takeIf { it.clientIdentifier == c.serverId } ?: return@async null
                withTimeoutOrNull(COPY_TIMEOUT_MS) {
                    runCatching {
                        val seasons = copySeasons.getOrPut(c) { api.fetchSeasons(srv.baseUrl, srv.accessToken, c.key) }
                        val s = seasons.firstOrNull { it.index == index } ?: return@runCatching emptyList()
                        api.fetchEpisodes(srv.baseUrl, srv.accessToken, s.ratingKey)
                    }.getOrNull()
                }
            }
        }.awaitAll().filterNotNull()
    }

    /** Settings › Preferred source, else the best quality, among the copies that answered. */
    private fun defaultCopy(): Copy {
        val all = listOf(pageCopy) + otherCopies.filter { it in copyDetails }
        val items = all.map { PlexItem(ratingKey = it.key, title = "", type = "movie", serverId = it.serverId) }
        val prefs = browseHost.prefs
        val chosen = CopyChooser.choose(items, prefs.preferredSources, browseHost.sourceStates.map { it.source.id }) { item ->
            copyDetails[Copy(item.serverId.orEmpty(), item.ratingKey)]?.let { d -> CopyLines.quality(d.videoResolution, d.hdrFormat, d.audioChannels, d.audioAtmos) }
        }
        return Copy(chosen.serverId.orEmpty(), chosen.ratingKey)
    }

    /** "Jellyfin · Den", "Plex · Home" for a copy's server. */
    private fun shortLabel(serverId: String): String {
        val st = browseHost.sourceStates.firstOrNull { it.server?.clientIdentifier == serverId || it.source.id == serverId }
        val srv = browseHost.serverById(serverId)?.takeIf { it.clientIdentifier == serverId }
        return when {
            st != null && st.source.isPlex -> "Plex · ${srv?.name ?: st.server?.name ?: "server"}"
            st != null -> st.source.label
            srv != null && srv.isPlex -> "Plex · ${srv.name}"
            else -> srv?.name ?: "Another server"
        }
    }

    /**
     * "Available on": one line per copy (its server, then resolution · HDR · audio). A movie plays the
     * picked copy from here on; a show opens the picked copy's page.
     */
    private fun showCopies() {
        val d = details ?: return
        val all = listOf(pageCopy) + otherCopies
        val current = if (d.isShow) pageCopy else (activeCopy ?: pageCopy)
        val options = all.map { c ->
            val info = copyDetails[c]
            val line = when {
                info != null -> CopyLines.version(
                    info.isShow, info.childCount,
                    DetailsFormat.resolutionBadge(info.videoResolution, info.hdrFormat),
                    DetailsFormat.audioBadge(info.audioCodec, info.audioChannels, info.audioAtmos)
                ) ?: "Details not available"
                copiesLoaded && copyDetails.isNotEmpty() -> "Can't reach it right now"
                else -> "Loading…"
            }
            PanelOption(shortLabel(c.serverId), line, checked = c == current)
        }
        browseHost.showOptions("Available on", options) { i ->
            val c = all.getOrNull(i) ?: return@showOptions
            if (d.isShow) {
                if (c == pageCopy) return@showOptions
                val others = all.filter { it != c }.map { PlexItem(ratingKey = it.key, title = d.title, type = "show", serverId = it.serverId) }
                browseHost.openDetails(PlexItem(ratingKey = c.key, title = d.title, type = "show", serverId = c.serverId, copies = others))
            } else {
                activeCopy = c
                headerAdapter.refresh()
                browseHost.showMessage("Plays from ${shortLabel(c.serverId)}")
            }
        }
    }

    /** Renders the header from the fragment's state; called on bind and to update it in place. */
    private fun bindHeader(v: View) {
        // Upright it leaves the banner above it
        v.updatePaddingRelative(top = resources.getDimensionPixelSize(R.dimen.details_header_top))
        val d = details
        val title = v.findViewById<TextView>(R.id.detailsTitle)
        val meta = v.findViewById<TextView>(R.id.detailsMeta)
        val ratings = v.findViewById<TextView>(R.id.detailsRatings)
        val tagline = v.findViewById<TextView>(R.id.detailsTagline)
        val summary = v.findViewById<TextView>(R.id.detailsSummary)
        val credits = v.findViewById<TextView>(R.id.detailsCredits)
        val status = v.findViewById<StatusView>(R.id.detailsStatus)
        val actions = v.findViewById<View>(R.id.detailsActions)

        val message = statusText
        if (statusIsError && message != null) {
            status.showError(message) {
                statusIsError = false
                statusText = "Loading…"
                headerAdapter.refresh()
                load(initial = details == null)
            }
        } else {
            status.text = message
        }
        v.findViewById<View>(R.id.detailsNote).visibility = if (browseHost.isRoomClient && d != null) View.VISIBLE else View.GONE
        if (d == null) {
            actions.visibility = View.INVISIBLE
            return
        }
        actions.visibility = View.VISIBLE

        title.text = d.title
        meta.text = DetailsFormat.join(
            d.year?.toString(),
            if (d.isShow) DetailsFormat.seasonCount(d.childCount) else d.durationMs?.let(::formatRuntime),
            d.contentRating,
            DetailsFormat.resolutionBadge(d.videoResolution, d.hdrFormat),
            DetailsFormat.audioBadge(d.audioCodec, d.audioChannels, d.audioAtmos),
            if (d.isShow) d.studio else null
        )
        setText(ratings, (DetailsFormat.ratingLabels(d.ratings) + listOfNotNull(DetailsFormat.userRatingLabel(d.userRating)))
            .joinToString("   "))
        setText(tagline, d.tagline)
        summary.text = d.summary.orEmpty()
        summary.visibility = if (d.summary.isNullOrBlank()) View.GONE else View.VISIBLE
        setText(credits, listOfNotNull(
            DetailsFormat.namesLine("Genres", d.genres),
            DetailsFormat.peopleLine(if (d.directors.size > 1) "Directors" else "Director", d.directors, 2),
            DetailsFormat.peopleLine("Starring", d.roles)
        ).joinToString("\n"))

        // A partly watched movie: a thin bar and the time left.
        val left = if (d.isShow) null else DetailsFormat.timeLeft(d.viewOffsetMs, d.durationMs)
        v.findViewById<View>(R.id.detailsProgress).visibility = if (left != null) View.VISIBLE else View.GONE
        if (left != null) {
            v.findViewById<TextView>(R.id.detailsTimeLeft).text = left
            v.findViewById<ProgressBar>(R.id.detailsProgressBar).progress =
                ((DetailsFormat.progress(d.viewOffsetMs, d.durationMs) ?: 0f) * 1000).toInt()
        }

        bindActions(v, d)
        if (wantPrimaryFocus && pendingFocusEpisode == null) {
            val primary = v.findViewById<View>(R.id.btnPrimary)
            if (primary.visibility == View.VISIBLE) {
                wantPrimaryFocus = false
                primary.post { if (view != null) primary.requestFocus() }
            }
        }
    }

    private fun setText(view: TextView, text: String?) {
        view.text = text.orEmpty()
        view.visibility = if (text.isNullOrBlank()) View.GONE else View.VISIBLE
    }

    private fun bindActions(v: View, d: PlexDetails) {
        val primary = v.findViewById<TextView>(R.id.btnPrimary)
        val secondary = v.findViewById<TextView>(R.id.btnSecondary)
        if (d.isShow) {
            val next = nextEpisode
            if (next == null) {
                // Still loading the episodes (or none): keep the button's place without offering it.
                primary.visibility = if (seasons.isEmpty() && statusText == null) View.INVISIBLE else View.GONE
                secondary.visibility = View.GONE
            } else {
                val code = listOfNotNull(next.seasonIndex?.let { "S$it" }, next.episodeIndex?.let { "E$it" }).joinToString(" ")
                val resume = resumePoint(next.viewOffsetMs, next.durationMs)
                primary.visibility = View.VISIBLE
                primary.text = if (resume != null) "Resume $code" else "Play $code"
                primary.setOnClickListener { play(next.ratingKey, resume ?: 0L, titleOf(next)) }
                secondary.visibility = if (resume != null) View.VISIBLE else View.GONE
                secondary.text = "From start"
                secondary.setOnClickListener { play(next.ratingKey, 0L, titleOf(next)) }
            }
        } else {
            val resume = resumePoint(d.viewOffsetMs, d.durationMs)
            primary.visibility = View.VISIBLE
            if (resume != null) {
                primary.text = "Resume from ${formatClock(resume)}"
                primary.setOnClickListener { play(d.ratingKey, resume, ItemTitle.of(d)) }
                secondary.visibility = View.VISIBLE
                secondary.text = "Play from start"
                secondary.setOnClickListener { play(d.ratingKey, 0L, ItemTitle.of(d)) }
            } else {
                primary.text = "Play"
                primary.setOnClickListener { play(d.ratingKey, 0L, ItemTitle.of(d)) }
                secondary.visibility = View.GONE
            }
        }

        v.findViewById<View>(R.id.btnTrailer).visibility = if (trailer() != null) View.VISIBLE else View.GONE
        bindDownloadButton(v.findViewById(R.id.btnDownload), d)

        val sources = v.findViewById<TextView>(R.id.btnSources)
        if (otherCopies.isEmpty()) {
            sources.visibility = View.GONE
        } else {
            sources.visibility = View.VISIBLE
            val n = otherCopies.size + 1
            val playing = if (d.isShow) null else (activeCopy ?: pageCopy).let { shortLabel(it.serverId) }
            sources.text = listOfNotNull("Available on $n", playing).joinToString(" · ")
            sources.setOnClickListener { showCopies() }
        }

        val watched = v.findViewById<TextView>(R.id.btnWatched)
        watched.visibility = if (browseHost.isRoomClient) View.GONE else View.VISIBLE
        watched.text = if (d.isWatched) "Mark unwatched" else "Mark watched"
        watched.setCompoundDrawablesRelativeWithIntrinsicBounds(if (d.isWatched) R.drawable.ic_check else 0, 0, 0, 0)
    }

    private fun trailer(): PlexExtra? = extras.firstOrNull { it.isTrailer }

    // ------------------- downloads -------------------

    /** This server's downloads by rating key, read once per refresh. */
    private var downloadStatuses: Map<String, DownloadStatus> = emptyMap()
    private var downloadTick: Job? = null

    private val onDownloadsChanged: () -> Unit = { if (view != null) refreshDownloads() }

    override fun onStart() {
        super.onStart()
        KlexDownloads.peek()?.addListener(onDownloadsChanged)
        refreshDownloads()
    }

    override fun onStop() {
        KlexDownloads.peek()?.removeListener(onDownloadsChanged)
        downloadTick?.cancel()
        super.onStop()
    }

    /** Re-reads the download states and updates the button and the episode badges in place. */
    private fun refreshDownloads() {
        if (view == null) return
        val server = pageServer
        val engine = KlexDownloads.peek()
        downloadStatuses = if (server != null && engine != null) engine.statusesFor(server.clientIdentifier) else emptyMap()
        headerAdapter.current?.let { h -> details?.let { bindDownloadButton(h.findViewById(R.id.btnDownload), it) } }
        if (page.isComputingLayout) page.post { if (view != null) episodeAdapter.refreshBadges() } else episodeAdapter.refreshBadges()
        // Percentages move without an engine event: look again shortly while something is downloading.
        downloadTick?.cancel()
        if (downloadStatuses.values.any { it.isActive }) {
            downloadTick = viewLifecycleOwner.lifecycleScope.launch {
                delay(1500)
                refreshDownloads()
            }
        }
    }

    /** Movie: its state ("Downloading 42%", "Downloaded"). Show: the selected season's count. */
    private fun bindDownloadButton(button: TextView, d: PlexDetails) {
        // Downloads are for Plex servers only: no button (so no focus stop) with Jellyfin.
        if (pageServer?.isPlex != true || (d.isShow && episodeAdapter.itemCount == 0)) {
            button.visibility = View.GONE
            return
        }
        button.visibility = View.VISIBLE
        button.text = if (!d.isShow) DownloadFormat.buttonLabel(downloadStatuses[d.ratingKey]) else {
            val eps = episodeAdapter.episodes
            val done = eps.count { downloadStatuses[it.ratingKey] == DownloadStatus.Done }
            val busy = eps.count { downloadStatuses[it.ratingKey]?.isUnfinished == true }
            when {
                busy > 0 -> "Downloading $busy…"
                done > 0 -> "Downloaded $done of ${eps.size}"
                else -> getString(R.string.details_download) + "…"
            }
        }
        val allDone = if (d.isShow) episodeAdapter.episodes.all { downloadStatuses[it.ratingKey] == DownloadStatus.Done }
        else downloadStatuses[d.ratingKey] == DownloadStatus.Done
        button.setCompoundDrawablesRelativeWithIntrinsicBounds(if (allDone) R.drawable.ic_check else R.drawable.ic_download, 0, 0, 0)
    }

    private fun onDownloadClicked() {
        val d = details ?: return
        val server = pageServer ?: return
        // From now on this page follows the downloads it starts.
        KlexDownloads.get(requireContext()).addListener(onDownloadsChanged)
        if (!d.isShow) {
            browseHost.downloads.downloadOrShow(server, d.ratingKey)
            return
        }
        val season = seasons.getOrNull(chipAdapter.selectedIndex)
        val label = season?.title?.takeIf { it.isNotBlank() } ?: season?.index?.let { "Season $it" } ?: "this season"
        val selected = episodeAdapter.episodes.getOrNull(lastEpisodeIndex) ?: nextEpisode
        browseHost.downloads.showSeasonPanel(server, label, episodeAdapter.episodes, selected)
    }

    // ------------------- actions -------------------

    private fun toggleWatched() {
        val d = details ?: return
        if (watchedBusy || browseHost.isRoomClient) return
        val target = !d.isWatched
        val verb = if (target) "watched" else "unwatched"
        if (d.isShow) {
            val n = d.leafCount?.let { " all $it episodes" } ?: " every episode"
            browseHost.showOptions("Mark$n of ${d.title} $verb?", listOf(PanelOption("Mark $verb"), PanelOption("Cancel"))) {
                if (it == 0) setWatched(d, target)
            }
        } else {
            setWatched(d, target)
        }
    }

    private fun setWatched(d: PlexDetails, watched: Boolean) {
        val server = pageServer ?: return
        val api = browseHost.api
        watchedBusy = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { api.setWatched(server.baseUrl, server.accessToken, d.ratingKey, watched) }
                // A merged title: every other copy too (each on its own server); failures are named.
                val failed = withContext(Dispatchers.IO) {
                    otherCopies.map { c ->
                        async {
                            val srv = browseHost.serverById(c.serverId)?.takeIf { it.clientIdentifier == c.serverId } ?: return@async shortLabel(c.serverId)
                            runCatching { api.setWatched(srv.baseUrl, srv.accessToken, c.key, watched) }.exceptionOrNull()?.let { shortLabel(c.serverId) }
                        }
                    }.awaitAll().filterNotNull()
                }
                playedCopy = null
                mergedState = null
                if (requireArguments().containsKey(ARG_STATE_OFFSET)) {
                    requireArguments().putLong(ARG_STATE_OFFSET, 0L)
                    requireArguments().putInt(ARG_STATE_VIEWS, if (watched) 1 else 0)
                }
                browseHost.showMessage(
                    (if (watched) "Marked watched" else "Marked unwatched") +
                            if (failed.isEmpty()) "" else " (not on ${failed.joinToString(", ")})"
                )
                // Re-read the header; a show's episodes change too.
                episodesBySeason.clear()
                pendingFocusEpisode = null
                load(initial = false)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Marking ${d.ratingKey} watched=$watched failed", t)
                browseHost.showMessage("Couldn't mark it ${if (watched) "watched" else "unwatched"}")
            } finally {
                watchedBusy = false
            }
        }
    }

    private fun onPersonClicked(p: PlexPerson) {
        // Only cast ids work with ?actor=; crew members are searched by name.
        // ✅ By value: a header reload (Mark watched, playback) replaces the details, not the cast row.
        val isCast = details?.roles?.any { it.id == p.id && it.name == p.name } == true
        browseHost.openPersonSearch(p.name, if (isCast) p.id else null, pageServer?.clientIdentifier)
    }

    private fun onRowItemClicked(row: HubRow, item: PlexItem) {
        if (row.id == EXTRAS_ROW) play(item.ratingKey, 0L, extraTitle(item)) else browseHost.openDetails(item)
    }

    // ------------------- episodes -------------------

    private fun setupChips(v: View) {
        val rv = v.findViewById<SelectedFocusRecyclerView>(R.id.seasonChips)
        rv.layoutManager = RowLayoutManager(requireContext())
        rv.itemAnimator = null
        rv.startOnKeyline(insetPx = 0, frame = v)
        // Entering the chips from Play or the episodes lands on the season being shown.
        rv.selectedPosition = { chipAdapter.selectedIndex }
    }

    private fun bindChips(v: View) {
        val rv = v.findViewById<RecyclerView>(R.id.seasonChips)
        if (rv.adapter !== chipAdapter) {
            rv.adapter = chipAdapter
            if (chipAdapter.selectedIndex >= 0) rv.scrollToPosition(chipAdapter.selectedIndex)
        }
    }

    /** The focused (or next) episode under the grid on touch: code, title, runtime, then its summary. */
    private fun renderEpisodeInfo(e: PlexEpisode) {
        if (!infoRow.shown) return
        val code = listOfNotNull(e.seasonIndex?.let { "S$it" }, e.episodeIndex?.let { "E$it" }).joinToString(" ")
        val head = listOfNotNull(code.ifBlank { null }, e.title, e.durationMs?.let { formatRuntime(it) })
            .joinToString("  ·  ")
        episodeInfoText = if (e.summary.isNullOrBlank()) head else "$head\n${e.summary}"
        infoRow.refresh()
    }

    private fun nextToWatch(eps: List<PlexEpisode>): PlexEpisode? =
        eps.firstOrNull { it.progress != null } ?: eps.firstOrNull { !it.isWatched } ?: eps.firstOrNull()

    private fun onEpisodeClicked(e: PlexEpisode) {
        val resume = resumePoint(e.viewOffsetMs, e.durationMs)
        if (resume == null || browseHost.isRoomClient) {
            play(e.ratingKey, 0L, titleOf(e))
            return
        }
        // Settings > Partly watched titles decides: ask (the default for episodes), resume or start over.
        browseHost.playPartlyWatched(e.title, e.ratingKey, resume, continueWatching = false) { play(e.ratingKey, it, titleOf(e)) }
    }

    private fun titleOf(e: PlexEpisode) = ItemTitle.of(e, details?.title)

    /** A trailer or another extra: its own title over its still. */
    private fun extraTitle(item: PlexItem) = ItemTitle(item.title, details?.title.orEmpty(), item.thumb)

    private fun play(ratingKey: String, startMs: Long, about: ItemTitle) {
        pendingFocusEpisode = null
        // A merged movie plays the chosen copy (it reports to that copy's server).
        val copy = activeCopy?.takeIf { !isShow && ratingKey == key && it != pageCopy }
        if (copy != null) browseHost.play(copy.key, startMs, copy.serverId, about.copy(art = null)) // the artwork is this page's server's
        else browseHost.play(ratingKey, startMs, pageServer?.clientIdentifier, about)
    }
}
