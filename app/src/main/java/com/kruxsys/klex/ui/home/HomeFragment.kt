package com.kruxsys.klex.ui.home

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.R
import com.kruxsys.klex.sources.ServerDirectory
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.ConnectionAwareScreen
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.OfflineText
import com.kruxsys.klex.downloads.DownloadStore
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.formatRuntime
import com.kruxsys.klex.ui.common.playPartlyWatched
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Continue Watching and the server's home hubs (On Deck, Recently Added per library, ...), under a
 * Netflix-style billboard: the hero shows the first Continue Watching (else first hub) item, then
 * follows the focused card after [HERO_DEBOUNCE_MS], so a fast scroll loads one backdrop, not one per card.
 */
class HomeFragment : Fragment(), PlaybackAwareScreen, ConnectionAwareScreen, BackAwareScreen {

    private lateinit var rows: RecyclerView
    private lateinit var status: StatusView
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
        val heroInfo = view.findViewById<TextView>(R.id.heroInfo)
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
        rows.layoutManager = object : LinearLayoutManager(requireContext()) {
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
        rows.adapter = adapter
        rows.itemAnimator = null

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
        heroPlay.text = if (playable && item.viewOffsetMs > 0L) "▶  Resume" else "▶  Play"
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
            item.viewOffsetMs.takeIf { it > 0L && item.durationMs != null }?.let { "${formatRuntime(item.durationMs!! - it)} left" }
        ).joinToString(" · ")
    }

    private fun playFromHero(row: HubRow, item: PlexItem) {
        if (item.type == "movie" || item.type == "episode") {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = row.id == CONTINUE_ID, serverId = item.serverId)
        } else {
            browseHost.openDetails(item)
        }
    }

    private fun onItemClick(row: HubRow, item: PlexItem) {
        // Continue Watching resumes straight away; everything else opens its details.
        if (row.id == CONTINUE_ID && (item.type == "movie" || item.type == "episode")) {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = true, serverId = item.serverId)
        } else {
            browseHost.openDetails(item)
        }
    }

    private fun load(quiet: Boolean = false) {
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
                    // ✅ One row failing still shows the other; both failing is an error, not "Nothing here yet".
                    hbResult.exceptionOrNull()?.takeIf { cwResult.isFailure }?.let { throw it }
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
                status.text = if (out.isEmpty()) "Nothing here yet. Pick a library on the left." else ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexHome", "Home load failed", t)
                if (!quiet || adapter.itemCount == 0) status.showError("Couldn't load Home: ${ErrorText.describe(t)}") { load() }
            }
        }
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
        const val HERO_ART_W = 1280
        const val HERO_ART_H = 720
        val BROWSABLE = setOf("movie", "show", "season", "episode")
    }
}
