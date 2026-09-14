package com.example.plexsync.ui.details

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.os.bundleOf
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
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.PlaybackAwareScreen
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.SelectedFocusRecyclerView
import com.example.plexsync.ui.common.formatClock
import com.example.plexsync.ui.common.formatRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A movie (Resume / Play from start) or a show (season chips + episodes, focused on what to watch
 * next). Opening an episode or season shows its show with that episode/season selected.
 */
class DetailsFragment : Fragment(), PlaybackAwareScreen {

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
    private lateinit var btnPrimary: TextView
    private lateinit var btnSecondary: TextView
    private lateinit var note: TextView
    private lateinit var status: TextView
    private lateinit var seasonChips: SelectedFocusRecyclerView
    private lateinit var episodesFrame: View
    private lateinit var episodesList: RecyclerView
    private lateinit var chipAdapter: SeasonChipAdapter
    private lateinit var episodeAdapter: EpisodeAdapter

    private var itemMeta: PlexPlaybackMeta? = null
    private var seasons: List<PlexSeason> = emptyList()
    private val episodesBySeason = HashMap<String, List<PlexEpisode>>()
    private var seasonJob: Job? = null
    private var pendingFocusEpisode: String? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_details, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        backdrop = view.findViewById(R.id.backdrop)
        title = view.findViewById(R.id.detailsTitle)
        meta = view.findViewById(R.id.detailsMeta)
        summary = view.findViewById(R.id.detailsSummary)
        btnPrimary = view.findViewById(R.id.btnPrimary)
        btnSecondary = view.findViewById(R.id.btnSecondary)
        note = view.findViewById(R.id.detailsNote)
        status = view.findViewById(R.id.detailsStatus)
        seasonChips = view.findViewById(R.id.seasonChips)
        episodesFrame = view.findViewById(R.id.episodesFrame)
        episodesList = view.findViewById(R.id.episodes)

        for (b in listOf(btnPrimary, btnSecondary)) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }

        chipAdapter = SeasonChipAdapter { index -> selectSeason(index, focusEpisodes = false) }
        seasonChips.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        seasonChips.adapter = chipAdapter
        // Entering the chips from Play or the episodes lands on the season being shown.
        seasonChips.selectedPosition = { chipAdapter.selectedIndex }
        seasonChips.itemAnimator = null

        episodeAdapter = EpisodeAdapter(server = { browseHost.server }, onClick = ::onEpisodeClicked)
        episodesList.layoutManager = LinearLayoutManager(requireContext())
        episodesList.adapter = episodeAdapter
        episodesList.itemAnimator = null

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

                // Which season to show: the requested one, the one holding the episode to refocus,
                // or the first with something unwatched.
                val focusKey = pendingFocusEpisode
                val seasonIndex = pickSeasonIndex(focusKey)
                chipAdapter.submit(seasons, seasonIndex)
                // The selected chip must be laid out to take focus when the row is entered.
                seasonChips.scrollToPosition(seasonIndex)
                selectSeason(seasonIndex, focusEpisodes = focusKey != null || !initial)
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

    private fun selectSeason(index: Int, focusEpisodes: Boolean) {
        val season = seasons.getOrNull(index) ?: return
        chipAdapter.select(index)

        val cached = episodesBySeason[season.ratingKey]
        if (cached != null) {
            showEpisodes(cached, focusEpisodes)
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
                if (chipAdapter.selectedIndex == index) showEpisodes(eps, focusEpisodes)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = "Couldn't load episodes"
            }
        }
    }

    private fun showEpisodes(eps: List<PlexEpisode>, focusEpisodes: Boolean) {
        episodeAdapter.submit(eps)
        renderShowActions(eps)

        val focusKey = pendingFocusEpisode
        val pos = focusKey?.let { k -> eps.indexOfFirst { it.ratingKey == k } }?.takeIf { it >= 0 }
        if (pos != null) pendingFocusEpisode = null
        episodesList.scrollToPosition(pos ?: 0)
        if (pos != null || (focusEpisodes && focusKey != null)) {
            episodesList.post { episodesList.findViewHolderForAdapterPosition(pos ?: 0)?.itemView?.requestFocus() }
        }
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

        val server = browseHost.server
        val url = server?.let { PlexThumbs.buildImageUrl(it.baseUrl, it.accessToken, m.art ?: m.thumb, 1280, 720) }
        if (url != null) backdrop.load(url) { crossfade(true) }

        val client = browseHost.isRoomClient
        note.visibility = if (client) View.VISIBLE else View.GONE
        note.text = "You're in a room: the host picks what plays"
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

    /** For a show: play the next episode to watch in the season on screen. */
    private fun renderShowActions(eps: List<PlexEpisode>) {
        val next = eps.firstOrNull { it.progress != null } ?: eps.firstOrNull { !it.isWatched } ?: eps.firstOrNull()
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
        browseHost.showOptions(
            e.title,
            listOf(PanelOption("Resume from ${formatClock(resume)}"), PanelOption("Play from start"))
        ) { i -> play(e.ratingKey, if (i == 0) resume else 0L) }
    }

    private fun play(ratingKey: String, startMs: Long) {
        pendingFocusEpisode = null
        browseHost.play(ratingKey, startMs)
    }
}
