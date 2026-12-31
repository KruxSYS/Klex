package com.kruxsys.klex.ui.home

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.R
import com.kruxsys.klex.merge.CopyChooser
import com.kruxsys.klex.merge.HomeRows
import com.kruxsys.klex.sources.ServerDirectory
import com.kruxsys.klex.sources.SourceState
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.ConnectionAwareScreen
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.SourcesAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.HeaderAdapter
import com.kruxsys.klex.ui.common.ListLayoutManager
import com.kruxsys.klex.ui.common.OfflineText
import com.kruxsys.klex.downloads.DownloadStore
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.formatRuntime
import com.kruxsys.klex.ui.common.playPartlyWatched
import com.kruxsys.klex.ui.common.detach
import com.kruxsys.klex.ui.details.DetailsFormat
import com.kruxsys.klex.withinOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Continue Watching and the server's home hubs (On Deck, Recently Added per library, ...), under a
 * Netflix-style billboard: the hero shows the first Continue Watching (else first hub) item, then
 * follows the focused card after [HERO_DEBOUNCE_MS], so a fast scroll loads one backdrop, not one per card.
 */
class HomeFragment : Fragment(), PlaybackAwareScreen, ConnectionAwareScreen, BackAwareScreen, SourcesAwareScreen {

    private lateinit var rows: RecyclerView
    private lateinit var status: StatusView
    private lateinit var sourceErrors: View
    private lateinit var heroInfo: TextView
    private lateinit var sourceErrorsText: TextView
    private lateinit var sourceErrorsRetry: TextView
    private lateinit var adapter: HubRowAdapter
    private var loadJob: Job? = null

    private lateinit var hero: View
    private lateinit var heroBackdrop: ImageView
    private lateinit var heroTitle: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroSummary: TextView
    private lateinit var heroPlay: TextView
    private val heroHandler = Handler(Looper.getMainLooper())
    private var heroRow: HubRow? = null
    private var heroItem: PlexItem? = null
    private var pendingHero: Runnable? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        rows = view.findViewById(R.id.rows)
        status = view.findViewById(R.id.status)
        hero = view.findViewById(R.id.hero)
        heroBackdrop = view.findViewById(R.id.heroBackdrop)
        heroTitle = view.findViewById(R.id.heroTitle)
        heroMeta = view.findViewById(R.id.heroMeta)
        heroSummary = view.findViewById(R.id.heroSummary)
        heroPlay = view.findViewById(R.id.heroPlay)
        heroInfo = view.findViewById(R.id.heroInfo)
        sourceErrors = view.findViewById(R.id.sourceErrors)
        sourceErrorsText = view.findViewById(R.id.sourceErrorsText)
        sourceErrorsRetry = view.findViewById(R.id.sourceErrorsRetry)
        sourceErrorsRetry.clickOnDpadCenter()
        sourceErrorsRetry.setOnClickListener { retryFailedSources() }
        showSourceBar(false)
        heroPlay.setOnClickListener { heroItem?.let { item -> heroRow?.let { row -> playFromHero(row, item) } } }
        heroInfo.setOnClickListener { heroItem?.let { browseHost.openDetails(it) } }
        for (b in listOf(heroPlay, heroInfo)) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }

        adapter = HubRowAdapter(
            server = { browseHost.server },
            onItemClick = ::onItemClick,
            scale = { CardSizes.scale(browseHost.prefs.cardSize) },
            onItemFocused = ::scheduleHero
        )
        // ✅ Focus brings the whole row into view, not just the focused card: going back up from a lower
        // row otherwise left the row's title above the clip at the hero's bottom edge.
        rows.layoutManager = object : ListLayoutManager(requireContext()) {
            override fun requestChildRectangleOnScreen(
                parent: RecyclerView,
                child: View,
                rect: android.graphics.Rect,
                immediate: Boolean,
                focusedChildVisible: Boolean
            ): Boolean = super.requestChildRectangleOnScreen(
                parent, child, android.graphics.Rect(0, 0, child.width, child.height), immediate, focusedChildVisible
            )
        }
        rows.itemAnimator = null
        if (DeviceProfile.isTouch(requireContext())) letHeroScroll() else {
            rows.adapter = adapter
            // Larger cards need the room, or the first row's titles are cut off at the bottom of the screen.
            val taller = (CardSizes.scale(browseHost.prefs.cardSize) - 1f).coerceAtLeast(0f) * resources.getDimension(R.dimen.card_wide_height)
            (rows.parent as View).updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin -= taller.roundToInt() }
        }

        load()
    }

    override fun onPlaybackStopped(lastRatingKey: String?) = load(quiet = true)

    /**
     * BACK below the first row goes back up to its first card (the hero follows) before the menu
     * opens; on the first row or the hero it does what it always did.
     */
    override fun onBackPressed(): Boolean {
        if (DeviceProfile.isTouch(requireContext())) return false
        val focus = view?.findFocus() ?: return false
        val rowView = rows.findContainingItemView(focus) ?: return false
        if (rows.getChildAdapterPosition(rowView) <= 0) return false
        rows.scrollToPosition(0)
        rows.post {
            val list = rows.findViewHolderForAdapterPosition(0)?.itemView?.findViewById<RecyclerView>(R.id.hubItems) ?: return@post
            list.scrollToPosition(0)
            list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
        return true
    }

    /** The connection failed or is being retried: show that (or the rows, once a server is back). */
    override fun onConnectionChanged() {
        if (view != null) load()
    }

    /** A source loaded, failed or came back: its rows join (or its error shows) without moving focus. */
    override fun onSourcesChanged() {
        if (view != null) load(quiet = adapter.itemCount > 0)
    }

    override fun onDestroyView() {
        pendingHero?.let(heroHandler::removeCallbacks)
        pendingHero = null
        super.onDestroyView()
    }

    /** A card took focus: show it in the hero once focus has rested there for a moment. */
    private fun scheduleHero(row: HubRow, item: PlexItem) {
        pendingHero?.let(heroHandler::removeCallbacks)
        if (item.ratingKey == heroItem?.ratingKey && row.id == heroRow?.id) return
        pendingHero = Runnable {
            pendingHero = null
            if (view != null) showHero(row, item)
        }.also { heroHandler.postDelayed(it, HERO_DEBOUNCE_MS) }
    }

    private fun showHero(row: HubRow, item: PlexItem) {
        val sameArt = heroItem?.let { heroArt(it) } == heroArt(item)
        heroRow = row
        heroItem = item
        hero.visibility = View.VISIBLE
        val isEpisode = item.type == "episode"
        heroTitle.text = if (isEpisode) item.grandparentTitle ?: item.title else item.title
        heroMeta.text = heroMetaLine(item)
        heroSummary.text = item.summary.orEmpty()
        heroSummary.visibility = if (item.summary.isNullOrBlank()) View.GONE else View.VISIBLE
        val playable = item.type == "movie" || isEpisode
        heroPlay.visibility = if (playable) View.VISIBLE else View.GONE
        heroPlay.text = if (playable && item.viewOffsetMs > 0L) "Resume" else "Play"
        // One fixed-size backdrop per settled focus, cached by Coil; the same art isn't reloaded.
        if (!sameArt || heroBackdrop.drawable == null) {
            heroBackdrop.loadPlexImage(ServerDirectory.forItem(item, browseHost.server), heroArt(item), HERO_ART_W, HERO_ART_H)
        }
    }

    private fun heroArt(item: PlexItem): String? = item.art ?: item.thumb

    private fun heroMetaLine(item: PlexItem): String = when (item.type) {
        "episode" -> listOfNotNull(
            item.parentIndex?.let { "S$it" },
            item.index?.let { "E$it" },
            item.title,
            item.durationMs?.let { formatRuntime(it) }
        ).joinToString(" · ")
        "show", "season" -> listOfNotNull(
            item.year?.toString(),
            item.contentRating,
            item.leafCount?.let { "$it episode${if (it == 1) "" else "s"}" }
        ).joinToString(" · ")
        else -> listOfNotNull(
            item.year?.toString(),
            item.contentRating,
            item.durationMs?.let { formatRuntime(it) },
            DetailsFormat.timeLeft(item.viewOffsetMs, item.durationMs)
        ).joinToString(" · ")
    }

    private fun playFromHero(row: HubRow, item: PlexItem) {
        if (item.type == "movie" || item.type == "episode") {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = row.id == CONTINUE_ID || row.id.endsWith(".continue"), serverId = item.serverId, about = ItemTitle.of(item))
        } else {
            browseHost.openDetails(item)
        }
    }

    private fun onItemClick(row: HubRow, item: PlexItem) {
        // Continue Watching resumes straight away; everything else opens its details.
        if (row.id == CONTINUE_ID && (item.type == "movie" || item.type == "episode")) {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = true, serverId = item.serverId, about = ItemTitle.of(item))
        } else {
            browseHost.openDetails(item)
        }
    }

    private fun load(quiet: Boolean = false) {
        // Several sources signed in: every one that loaded, merged (or by source), each on its own time.
        val states = browseHost.sourceStates
        if (states.size > 1) {
            val ready = states.filter { it.ready }
            showSourceErrors()
            if (ready.isNotEmpty()) return loadSources(ready, quiet)
            if (states.any { it.loading } && browseHost.connectionError == null) {
                status.text = "Loading…"
                return
            }
        } else {
            showSourceBar(false)
        }
        val server = browseHost.server ?: run {
            val error = browseHost.connectionError
            // Offline with downloads: say what still works (Downloads is in the menu); Retry as before.
            val text = if (error != null && browseHost.isOffline && DownloadStore.hasAny(requireContext())) "${OfflineText.MESSAGE}.\n$error" else error
            if (text != null) status.showError(text) { browseHost.retryConnection() }
            else status.text = "Loading Plex servers…"
            return
        }
        val api = browseHost.api

        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!quiet) status.text = "Loading…"
            try {
                val (continuing, hubs) = withContext(Dispatchers.IO) {
                    val cw = async { runCatching { api.fetchContinueWatching(server.baseUrl, server.accessToken) } }
                    val hb = async { runCatching { api.fetchHomeHubs(server.baseUrl, server.accessToken) } }
                    val cwResult = cw.await()
                    val hbResult = hb.await()
                    HomeRows.failure(cwResult, hbResult)?.let { throw it }
                    cwResult.getOrDefault(emptyList()) to hbResult.getOrDefault(emptyList())
                }

                val out = ArrayList<HubRow>()
                val cw = continuing.filter { it.type in BROWSABLE }
                if (cw.isNotEmpty()) out.add(HubRow(CONTINUE_ID, "Continue Watching", cw, wide = true))

                for (hub in hubs) {
                    val id = hub.identifier.ifBlank { hub.key ?: hub.title }
                    // The dedicated endpoint already covered this row.
                    if (cw.isNotEmpty() && id.contains("continue", ignoreCase = true)) continue
                    val items = hub.items.filter { it.type in BROWSABLE }
                    if (items.isEmpty()) continue
                    out.add(HubRow(id, hub.title, items, wide = true))
                }

                // The billboard starts on the first Continue Watching item, else the first hub item;
                // after a refresh it keeps the item it shows if that is still on Home.
                val keep = heroItem?.let { h -> out.firstOrNull { r -> r.items.any { it.ratingKey == h.ratingKey } } }
                val first = keep ?: out.firstOrNull()
                if (first != null) showHero(first, first.items.firstOrNull { it.ratingKey == heroItem?.ratingKey } ?: first.items.first())
                else hero.visibility = View.INVISIBLE
                adapter.submitList(out) {
                    if (!quiet) rows.post { rows.findViewHolderForAdapterPosition(0)?.itemView?.let { focusFirstCard(it) } }
                }
                status.text = if (out.isEmpty()) NOTHING_YET else ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexHome", "Home load failed", t)
                if (!quiet || adapter.itemCount == 0) status.showError("Couldn't load Home: ${ErrorText.describe(t)}") { load() }
            }
        }
    }

    /**
     * Several sources: each one's Continue Watching and home rows at once, each within
     * [SOURCE_TIMEOUT_MS] (✅ a slow or dead one never holds the others up: it is named in the error bar
     * instead), then merged ([HomeRows]).
     */
    private fun loadSources(ready: List<SourceState>, quiet: Boolean) {
        val api = browseHost.api
        val merge = browseHost.prefs.mergeLibraries
        val preferred = browseHost.prefs.preferredSources
        val order = browseHost.sourceStates.map { it.source.id }
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!quiet) status.text = "Loading…"
            val homes = withContext(Dispatchers.IO) {
                ready.map { st ->
                    async {
                        val srv = st.server ?: return@async (null as HomeRows.SourceHome?) to st
                        withinOrNull(SOURCE_TIMEOUT_MS) {
                            val cw = async { runCatching { api.fetchContinueWatching(srv.baseUrl, srv.accessToken) } }
                            val hb = async { runCatching { api.fetchHomeHubs(srv.baseUrl, srv.accessToken) } }
                            val c = cw.await()
                            val h = hb.await()
                            if (HomeRows.failure(c, h) != null) null
                            else HomeRows.SourceHome(st.source.label, c.getOrDefault(emptyList()), h.getOrDefault(emptyList()))
                        }.also { if (it == null) Log.w("PlexHome", "Home of ${st.source.label} didn't load in time") } to st
                    }
                }.awaitAll()
            }
            failedHere = homes.filter { it.first == null }.map { it.second.source.label }
            showSourceErrors()
            val sources = homes.mapNotNull { it.first }
            if (sources.isEmpty()) {
                // The rows from before stay; the bar names the sources and has Retry.
                if (adapter.itemCount == 0) status.showError("Couldn't load Home from any source") { load() } else status.text = ""
                return@launch
            }
            val pick: (List<PlexItem>) -> PlexItem = { CopyChooser.choose(it, preferred, order) }
            val rows = (if (merge) HomeRows.merged(sources, pick) else HomeRows.bySource(sources))
                .map { HubRow(it.id, it.title, it.items, wide = true) }
            val keep = heroItem?.let { h -> rows.firstOrNull { r -> r.items.any { it.ratingKey == h.ratingKey } } }
            val first = keep ?: rows.firstOrNull()
            if (first != null) showHero(first, first.items.firstOrNull { it.ratingKey == heroItem?.ratingKey } ?: first.items.first())
            else hero.visibility = View.INVISIBLE
            adapter.submitList(rows) {
                if (!quiet) rows.isNotEmpty().let { if (it) this@HomeFragment.rows.post { this@HomeFragment.rows.findViewHolderForAdapterPosition(0)?.itemView?.let { v -> focusFirstCard(v) } } }
            }
            status.text = if (rows.isEmpty()) NOTHING_YET else ""
        }
    }

    /** Sources whose Home didn't load this time (in addition to those whose libraries didn't). */
    private var failedHere: List<String> = emptyList()

    /**
     * ✅ RIGHT from More Info goes to Retry only while the bar is there. A next-focus id is followed even into a hidden
     * parent, and the focus was then on nothing you could see.
     */
    private fun showSourceBar(show: Boolean) {
        sourceErrors.isVisible = show
        heroInfo.nextFocusRightId = if (show) R.id.sourceErrorsRetry else R.id.heroInfo
    }

    /** The error bar: every source that can't be reached, in a short line, with Retry. */
    private fun showSourceErrors() {
        val states = browseHost.sourceStates
        val names = (states.filter { it.error != null && !it.loading }.map { it.source.label } + failedHere).distinct()
        if (states.size < 2 || names.isEmpty()) {
            showSourceBar(false)
            return
        }
        sourceErrorsText.text = "Can't reach ${names.joinToString(", ")}"
        showSourceBar(true)
    }

    /**
     * Touch: the hero and the bar of unreachable sources become the first item of the rows. On a phone the
     * bar goes under the hero: over it, as on the wide screens, it covered the title.
     */
    private fun letHeroScroll() {
        val res = resources
        (rows.parent as View).updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = 0 }
        val bar = sourceErrors.layoutParams as ViewGroup.MarginLayoutParams
        hero.detach()
        sourceErrors.detach()
        // The picture runs on under the first row
        val stage = FrameLayout(requireContext()).apply { clipChildren = false; addView(hero) }
        val top = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            addView(stage, ViewGroup.LayoutParams.MATCH_PARENT, res.getDimensionPixelSize(R.dimen.hero_height))
        }
        if (res.configuration.screenWidthDp >= 600) stage.addView(sourceErrors, bar) else {
            val gap = (8 * res.displayMetrics.density).toInt()
            top.addView(sourceErrors, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = res.getDimensionPixelSize(R.dimen.content_padding_start)
                setMargins(marginStart, gap, marginStart, 2 * gap)
            })
        }
        HeaderAdapter.scrollWith(rows, top, adapter)
    }

    private fun retryFailedSources() {
        val states = browseHost.sourceStates
        failedHere = emptyList()
        states.filter { it.error != null && !it.loading }.forEach { browseHost.retrySource(it.source.id) }
        sourceErrorsText.text = "Trying again…"
        load(quiet = true)
    }

    private fun focusFirstCard(rowView: View) {
        val list = rowView.findViewById<RecyclerView>(R.id.hubItems) ?: return
        // Only take focus when nothing on screen has it yet (e.g. first open), not after a refresh.
        // ✅ The hero's buttons count as nothing: the window's default focus landed on Resume at the
        // first launch but on the first card when Home was opened from the menu. Always the card now.
        val focus = activity?.currentFocus
        val heroFocused = focus != null && focus.parent === heroPlay.parent
        if (focus != null && focus.isShown && !heroFocused) return
        list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
    }

    private companion object {
        const val CONTINUE_ID = "continueWatching"
        const val HERO_DEBOUNCE_MS = 300L
        /** Each source's Home rows must come within this, or that source is named in the error bar. */
        const val SOURCE_TIMEOUT_MS = 10_000L
        const val HERO_ART_W = 1280
        const val HERO_ART_H = 720
        const val NOTHING_YET = "Nothing here yet. Pick a library from the menu."
        val BROWSABLE = setOf("movie", "show", "season", "episode")
    }
}
