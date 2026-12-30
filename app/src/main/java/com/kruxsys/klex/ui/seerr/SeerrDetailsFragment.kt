package com.kruxsys.klex.ui.seerr

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.net.toUri
import androidx.core.os.bundleOf
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.R
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.loadUrlImage
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.seerr.MediaStatus
import com.kruxsys.klex.seerr.RequestStatus
import com.kruxsys.klex.seerr.SeerrApi
import com.kruxsys.klex.seerr.SeerrDetails
import com.kruxsys.klex.seerr.SeerrException
import com.kruxsys.klex.seerr.SeerrFormat
import com.kruxsys.klex.seerr.SeerrNotAUserException
import com.kruxsys.klex.seerr.SeerrQuota
import com.kruxsys.klex.seerr.SeerrQuotaPart
import com.kruxsys.klex.seerr.SeerrRatings
import com.kruxsys.klex.seerr.SeerrRequest
import com.kruxsys.klex.seerr.SeerrSeason
import com.kruxsys.klex.seerr.SeerrSettings
import com.kruxsys.klex.seerr.SeerrUser
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.ChecklistRow
import com.kruxsys.klex.ui.PageScreen
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.ResizeAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.PageScrollView
import com.kruxsys.klex.ui.common.SelectedFocusRecyclerView
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.formatRuntime
import com.kruxsys.klex.ui.common.playPartlyWatched
import com.kruxsys.klex.ui.common.startOnPersonKeyline
import com.kruxsys.klex.ui.details.PersonAdapter
import java.time.LocalDate
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A Seerr title: what it is, where it stands (on Plex, requested, by whom), and what you can do —
 * Request (a show's seasons are ticked in the side panel), Watch on Plex once it's there, and cancel your
 * own pending request; a request manager can approve or decline here as well. A series also lists its
 * seasons and episodes, each marked on Plex / not on Plex / not aired yet (SeerrSeasonsSection).
 * BACK steps out one level: episode -> season chips -> buttons -> leave; cast -> buttons.
 */
class SeerrDetailsFragment : Fragment(), BackAwareScreen, ResizeAwareScreen, PageScreen {

    override val barTitle: CharSequence? get() = details?.title?.title
    override val showsBarTitle: Boolean get() = headingGone

    companion object {
        private const val ARG_TYPE = "mediaType"
        private const val ARG_ID = "tmdbId"
        private const val TAG = "PlexSeerr"

        fun newInstance(mediaType: String, tmdbId: Int) =
            SeerrDetailsFragment().apply { arguments = bundleOf(ARG_TYPE to mediaType, ARG_ID to tmdbId) }
    }

    private val mediaType get() = requireArguments().getString(ARG_TYPE)!!
    private val tmdbId get() = requireArguments().getInt(ARG_ID)
    private val isMovie get() = mediaType == "movie"
    private val seerr get() = browseHost.seerr

    private lateinit var backdrop: ImageView
    private lateinit var page: PageScrollView
    private lateinit var loading: StatusView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var summary: TextView
    private lateinit var ratingsView: TextView
    private lateinit var tagline: TextView
    private lateinit var credits: TextView
    private lateinit var castBlock: View
    private lateinit var castRow: SelectedFocusRecyclerView
    private lateinit var castAdapter: PersonAdapter
    private var ratings: SeerrRatings? = null
    private lateinit var buttons: List<TextView>
    private lateinit var note: TextView
    private lateinit var status: TextView
    private lateinit var seasonsPane: View
    private lateinit var seasonsSection: SeerrSeasonsSection

    private var details: SeerrDetails? = null
    private var me: SeerrUser? = null
    private var settings: SeerrSettings? = null
    private var quota: SeerrQuota? = null
    /** The show's episodes on Plex, by season and episode number; null when it isn't on Plex or Plex didn't answer. */
    private var plexEpisodes: Map<Int, Map<Int, PlexItem>>? = null
    private var busy = false
    /** The heading has scrolled away: the app bar holds the title. */
    private var headingGone = false
    private var landscape = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        FrameLayout(requireContext())

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        build()
        load(focus = true)
    }

    private fun isLandscape() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /** ✅ The activity isn't recreated when a phone is turned, so the page takes the other layout here. */
    override fun onScreenResized() {
        if (view == null || isLandscape() == landscape) return
        val season = seasonsSection.stop()
        build(season)
        if (details == null) return
        render(focus = false)
        page.post { onPageScrolled() }
    }

    /** The page's views for the screen as it is now; [season] is the one that was open. */
    private fun build(season: Int? = null) {
        landscape = isLandscape()
        val root = requireView() as FrameLayout
        root.removeAllViews()
        val view = layoutInflater.inflate(R.layout.fragment_seerr_details, root, true)
        backdrop = view.findViewById(R.id.backdrop)
        page = view.findViewById(R.id.seerrPage)
        loading = view.findViewById(R.id.seerrLoading)
        title = view.findViewById(R.id.seerrTitle)
        meta = view.findViewById(R.id.seerrMeta)
        summary = view.findViewById(R.id.seerrSummary)
        ratingsView = view.findViewById(R.id.seerrRatings)
        tagline = view.findViewById(R.id.seerrTagline)
        credits = view.findViewById(R.id.seerrCredits)
        castBlock = view.findViewById(R.id.seerrCastBlock)
        castRow = view.findViewById(R.id.seerrCast)
        castAdapter = PersonAdapter(server = { browseHost.server }) { person -> browseHost.openPersonSearch(person.name, null) }
        castRow.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        castRow.itemAnimator = null
        castRow.adapter = castAdapter
        castRow.startOnPersonKeyline()
        buttons = listOf(R.id.seerrAction1, R.id.seerrAction2, R.id.seerrAction3, R.id.seerrAction4).map { view.findViewById(it) }
        note = view.findViewById(R.id.seerrNote)
        status = view.findViewById(R.id.seerrStatus)
        for (b in buttons) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }
        seasonsPane = view.findViewById(R.id.seerrSeasonsPane)
        seasonsSection = SeerrSeasonsSection(
            pane = seasonsPane,
            summary = view.findViewById(R.id.seerrSeasonSummary),
            chips = view.findViewById<SelectedFocusRecyclerView>(R.id.seerrSeasonChips),
            episodes = view.findViewById<SelectedFocusRecyclerView>(R.id.seerrEpisodes),
            info = view.findViewById(R.id.seerrEpisodeInfo),
            seerr = seerr,
            scope = viewLifecycleOwner.lifecycleScope,
            onOpenOnPlex = { browseHost.openDetails(it) },
            onMessage = { browseHost.showMessage(it) },
            startSeason = season
        )
        if (landscape) page.innerList = seasonsPane
        val dim = view.findViewById<View>(R.id.pageDim)
        page.setOnScrollChangeListener { _: NestedScrollView, _, y, _, _ ->
            dim.alpha = (y.toFloat() / title.bottom.coerceAtLeast(1)).coerceIn(0f, 1f)
            onPageScrolled()
        }
        page.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> page.post(::fitToPage) }
    }

    private fun onPageScrolled() {
        val gone = page.scrollY > title.bottom - title.height / 3
        if (gone == headingGone) return
        headingGone = gone
        browseHost.barChanged()
    }

    /**
     * After a layout: the seasons pane reaches down to where the cast heading shows, and DOWN from the last line
     * of buttons goes to the cast (Android took the nearest episode, off to the side).
     */
    private fun fitToPage() {
        if (view == null || page.height == 0) return
        if (landscape) {
            val peek = if (castBlock.isVisible) resources.getDimensionPixelSize(R.dimen.seerr_cast_peek) else 0
            val height = maxOf(page.height - peek, resources.getDimensionPixelSize(R.dimen.seerr_pane_min_height))
            if (seasonsPane.layoutParams.height != height) seasonsPane.updateLayoutParams { this.height = height }
        }
        val shown = buttons.filter { it.isVisible }
        val lastLine = shown.maxOfOrNull { it.top }
        for (b in shown) b.nextFocusDownId = if (landscape && castBlock.isVisible && b.top == lastLine) R.id.seerrCast else View.NO_ID
    }

    /** From an episode to the season chips, from the chips or the cast to the buttons; then the screen closes. */
    override fun onBackPressed(): Boolean {
        val focus = view?.findFocus() ?: return false
        return when {
            seasonsSection.hasFocusInEpisodes(focus) -> seasonsSection.focusChips()
            seasonsSection.hasFocusInChips(focus) || castRow.hasFocus() -> buttons.firstOrNull { it.isVisible }?.requestFocus() == true
            else -> false
        }
    }

    /** Back from the link screen, opened from the error: try the new account. */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && view != null && details == null) load(focus = true)
    }

    // ------------------- loading -------------------

    private fun load(focus: Boolean) {
        if (details == null) loading.text = "Loading…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    coroutineScope {
                        val d = async { seerr.details(mediaType, tmdbId, fresh = true) }
                        val s = async { seerr.settings() }
                        val u = seerr.me()
                        val q = async { runCatching { seerr.quota(u.id) }.getOrNull() }
                        val details = d.await()
                        Loaded(details, u, s.await(), q.await(), plexEpisodesOf(details))
                    }
                }
                details = loaded.details
                me = loaded.user
                settings = loaded.settings
                quota = loaded.quota
                plexEpisodes = loaded.plexEpisodes
                seerr.noteStatus(loaded.details.title)
                render(focus)
                loadRatings()
            } catch (c: CancellationException) {
                throw c
            } catch (e: SeerrNotAUserException) {
                showLoadError(e.message.orEmpty(), getString(R.string.link_change)) { browseHost.openLink(LinkService.SEERR) }
            } catch (e: SeerrException) {
                showLoadError(SeerrFormat.errorLine(e.message), getString(R.string.status_retry)) { load(focus) }
            } catch (t: Throwable) {
                Log.w(TAG, "Seerr details failed", t)
                showLoadError("Couldn't load this from Seerr (${ErrorText.describe(t)})", getString(R.string.status_retry)) { load(focus) }
            }
        }
    }

    /** With nothing to show yet, the error and its button take the page; a page that is up stays. */
    private fun showLoadError(message: String, button: String, action: () -> Unit) {
        if (details != null) browseHost.showMessage(message) else loading.showAction(message, button, action = action)
    }

    /** Rotten Tomatoes / IMDb, after the page is up; a failure only leaves the line out. */
    private fun loadRatings() {
        viewLifecycleOwner.lifecycleScope.launch {
            ratings = try {
                withContext(Dispatchers.IO) { seerr.ratings(mediaType, tmdbId) }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Seerr ratings: ${e.message}")
                null
            }
            showRatings()
        }
    }

    private fun showRatings() {
        val line = SeerrFormat.ratingsLine(ratings)
        ratingsView.text = line.orEmpty()
        ratingsView.visibility = if (line == null) View.GONE else View.VISIBLE
    }

    private class Loaded(
        val details: SeerrDetails,
        val user: SeerrUser,
        val settings: SeerrSettings,
        val quota: SeerrQuota?,
        val plexEpisodes: Map<Int, Map<Int, PlexItem>>?
    )

    /**
     * The show's episodes on the Plex server being browsed, by season and number. Blocking. Seerr's
     * ratingKey is on its own Plex server: when that isn't this one, nothing matches and this is null.
     */
    private fun plexEpisodesOf(d: SeerrDetails): Map<Int, Map<Int, PlexItem>>? {
        if (isMovie) return null
        val key = d.title.ratingKey ?: return null
        val server = browseHost.server ?: return null
        return runCatching { browseHost.api.fetchShowEpisodes(server.baseUrl, server.accessToken, key) }
            .onFailure { Log.w(TAG, "Plex episodes for $key: ${it.message}") }
            .getOrNull()
            ?.filter { it.parentIndex != null && it.index != null }
            ?.groupBy { it.parentIndex!! }
            ?.mapValues { (_, eps) -> eps.associateBy { it.index!! } }
    }

    // ------------------- showing -------------------

    private fun render(focus: Boolean) {
        val d = details ?: return
        val t = d.title
        loading.text = ""
        page.isVisible = true
        browseHost.barChanged()
        // The episodes stand on the picture's bright side
        if (landscape && !isMovie) backdrop.alpha = 0.35f
        backdrop.loadUrlImage(SeerrApi.backdropUrl(t.backdropPath) ?: SeerrApi.posterUrl(t.posterPath))
        title.text = t.title
        meta.text = SeerrFormat.metaLine(t.year, isMovie, d.runtimeMin, shownSeasons(d).count { it.number > 0 }, t.voteAverage, d.certification)
        showRatings()
        tagline.text = d.tagline.orEmpty()
        tagline.visibility = if (d.tagline.isNullOrBlank()) View.GONE else View.VISIBLE
        summary.text = t.overview.orEmpty()
        val creditLines = SeerrFormat.creditLines(d.genres, d.directors, isMovie, d.cast)
        credits.text = creditLines.joinToString("\n")
        credits.visibility = if (creditLines.isEmpty()) View.GONE else View.VISIBLE
        // In place, once: re-rendering after a request must not rebuild the row under a focused card.
        if (castAdapter.itemCount == 0 && d.cast.isNotEmpty()) {
            castAdapter.submit(d.cast.map { PlexPerson(id = null, name = it.name, role = it.role, thumb = SeerrApi.profileUrl(it.profilePath)) })
        }
        castBlock.isVisible = d.cast.isNotEmpty()

        if (!isMovie) {
            val requested = requestedSeasons(d)
            seasonsSection.bind(tmdbId, shownSeasons(d).map { SeerrSeasonsSection.Season(it, it.number in requested) }, plexEpisodes)
        }
        // After the seasons: their Plex counts go into these lines.
        status.text = statusLines(d).joinToString("\n")

        val actions = actions(d)
        buttons.forEachIndexed { i, b ->
            val a = actions.getOrNull(i)
            b.visibility = if (a != null) View.VISIBLE else View.GONE
            if (a == null) return@forEachIndexed
            b.text = a.label
            b.setCompoundDrawablesRelativeWithIntrinsicBounds(a.icon, 0, 0, 0)
            b.setOnClickListener { if (!busy) a.run() }
        }
        note.text = noteText(d).orEmpty()
        note.visibility = if (note.text.isNullOrEmpty()) View.GONE else View.VISIBLE

        // After a request the button that had focus may be gone (Request -> Request more / nothing): move to the first one.
        val focused = activity?.currentFocus
        if (focus || focused == null || !focused.isShown) {
            buttons.firstOrNull { it.visibility == View.VISIBLE }?.requestFocus() ?: seasonsSection.focusChips()
        }
    }

    private fun seasonCount(d: SeerrDetails): String? {
        val n = shownSeasons(d).size
        return if (n == 0) null else "$n season${if (n == 1) "" else "s"}"
    }

    /** Where the title stands, and the requests made for it. */
    private fun statusLines(d: SeerrDetails): List<String> = buildList {
        val s = seerr.statusOf(d.title)
        if (!isMovie && d.seasons.isNotEmpty()) {
            val on = shownSeasons(d).filter { it.status == MediaStatus.AVAILABLE }.map { it.number }
            val partly = shownSeasons(d).filter { it.status == MediaStatus.PARTIALLY_AVAILABLE }.map { it.number }
            seasonsSection.overallLine()?.let(::add)
            SeerrCards.seasonsLabel(on)?.let { add("Complete on Plex: $it") }
            SeerrCards.seasonsLabel(partly)?.let { add("Partly on Plex: $it") }
            if (on.isEmpty() && partly.isEmpty()) SeerrCards.statusText(s)?.takeIf { s != MediaStatus.PENDING && s != MediaStatus.PROCESSING }?.let(::add)
        } else {
            SeerrCards.statusText(s)?.takeIf { s != MediaStatus.PENDING && s != MediaStatus.PROCESSING || d.requests.isEmpty() }?.let(::add)
        }
        for (r in d.requests.sortedByDescending { it.createdAt }.take(4)) add(requestLine(r))
    }

    /** "Season 2 requested by Carol · Nov 21 · waiting for approval" */
    private fun requestLine(r: SeerrRequest): String = listOfNotNull(
        (if (isMovie) null else SeerrCards.seasonsLabel(r.seasons))?.let { "$it requested" } ?: "Requested",
        r.requestedByName?.let { " by ${if (r.requestedById == me?.id) "you" else it}" }
    ).joinToString("") + " · " + listOfNotNull(r.createdAt?.let(SeerrCards::ago), SeerrCards.requestStatusText(r)).joinToString(" · ")

    private class Action(val label: String, @DrawableRes val icon: Int = 0, val run: () -> Unit)

    /** The buttons, in order: what fits the title's state first (the first one is the primary button). */
    private fun actions(d: SeerrDetails): List<Action> {
        val user = me ?: return emptyList()
        val s = seerr.statusOf(d.title)
        // Seerr's ratingKey is a Plex one: "Play on Plex" only while a Plex server is browsed.
        val watch = d.title.ratingKey?.takeIf { browseHost.server?.isPlex == true && (s == MediaStatus.AVAILABLE || s == MediaStatus.PARTIALLY_AVAILABLE) }
            ?.let { key -> Action(if (isMovie) "Play on Plex" else "Watch on Plex", R.drawable.ic_play) { watchOnPlex(key) } }
        val trailer = d.trailerUrl?.let { url -> Action(getString(R.string.details_trailer)) { openTrailer(url) } }
        val request = if (!user.canRequest(isMovie)) null else when {
            isMovie -> if (movieRequestable(d)) Action("Request", run = ::requestMovie) else null
            requestableSeasons(d).isNotEmpty() -> Action(if (d.requests.isEmpty() && s != MediaStatus.PARTIALLY_AVAILABLE) "Request" else "Request more", run = ::requestSeasons)
            else -> null
        }
        val manageable = manageableRequests(d)
        val manage = when {
            manageable.isEmpty() -> null
            user.canManageRequests && manageable.any { it.status == RequestStatus.PENDING } -> Action("Approve or decline", run = ::manageRequests)
            user.canManageRequests -> Action("Manage requests", run = ::manageRequests)
            else -> Action("Cancel request", run = ::manageRequests)
        }
        val ordered = if (s == MediaStatus.AVAILABLE) listOf(watch, request, manage) else listOf(request, watch, manage)
        return (ordered + trailer).filterNotNull()
    }

    /** Why there's no Request button, or what's left of the quota. */
    private fun noteText(d: SeerrDetails): String? {
        val user = me ?: return null
        val canAsk = if (isMovie) movieRequestable(d) else requestableSeasons(d).isNotEmpty()
        if (!canAsk) return null
        if (!user.canRequest(isMovie)) return "Your Seerr account can't request ${if (isMovie) "movies" else "series"}."
        val part = quotaPart() ?: return null
        val what = if (isMovie) "movie" else "season"
        return "${part.remaining} of ${part.limit} $what requests left" + (part.days?.let { " this ${if (it == 7) "week" else "$it days"}" } ?: "")
    }

    private fun quotaPart(): SeerrQuotaPart? =
        quota?.let { if (isMovie) it.movie else it.tv }?.takeIf { it.limit != null && it.remaining != null }

    // ------------------- what can be done -------------------

    private fun activeRequest(r: SeerrRequest) = r.status == RequestStatus.PENDING || r.status == RequestStatus.APPROVED

    private fun movieRequestable(d: SeerrDetails): Boolean {
        val s = seerr.statusOf(d.title)
        return (s == MediaStatus.UNKNOWN || s == MediaStatus.DELETED) && d.requests.none(::activeRequest)
    }

    /** Seasons that are shown: season 0 (specials) only when Seerr allows special episodes. */
    private fun shownSeasons(d: SeerrDetails): List<SeerrSeason> =
        d.seasons.filter { it.number > 0 || settings?.specialEpisodes == true }

    private fun requestedSeasons(d: SeerrDetails): Map<Int, SeerrRequest> =
        d.requests.filter(::activeRequest).flatMap { r -> r.seasons.map { it to r } }.toMap()

    private fun requestableSeasons(d: SeerrDetails): List<SeerrSeason> {
        val requested = requestedSeasons(d)
        return shownSeasons(d).filter { (it.status == MediaStatus.UNKNOWN || it.status == MediaStatus.DELETED) && it.number !in requested }
    }

    /** Requests you may act on: any for a request manager, your own pending ones otherwise. */
    private fun manageableRequests(d: SeerrDetails): List<SeerrRequest> {
        val user = me ?: return emptyList()
        return d.requests.filter { user.canManageRequests || (it.requestedById == user.id && it.status == RequestStatus.PENDING) }
    }

    // ------------------- actions -------------------

    /**
     * A movie plays (resuming per Settings › Partly watched); a series opens its Plex page, where the
     * episodes are. Seerr's ratingKey is on Seerr's Plex server: on another server the lookup fails and
     * that's said instead.
     */
    private fun watchOnPlex(ratingKey: String) {
        val d = details ?: return
        if (!isMovie) {
            browseHost.openDetails(PlexItem(ratingKey = ratingKey, title = d.title.title, type = "show", serverId = browseHost.server?.takeIf { it.isPlex }?.clientIdentifier))
            return
        }
        val server = browseHost.server?.takeIf { it.isPlex } ?: return browseHost.showMessage("Not connected to a Plex server")
        viewLifecycleOwner.lifecycleScope.launch {
            val plex = try {
                withContext(Dispatchers.IO) { browseHost.api.fetchDetails(server.baseUrl, server.accessToken, ratingKey) }
            } catch (c: CancellationException) {
                throw c
            } catch (e: Exception) {
                Log.w(TAG, "Play on Plex $ratingKey: ${e.message}")
                browseHost.showMessage("Couldn't find this on ${server.name}")
                return@launch
            }
            browseHost.playPartlyWatched(
                title = plex.title,
                ratingKey = plex.ratingKey,
                resumeMs = plex.viewOffsetMs.takeIf { it > 0L },
                continueWatching = false,
                serverId = server.clientIdentifier,
                about = ItemTitle.of(plex)
            )
        }
    }

    private fun trailerIntent(url: String) = Intent(Intent.ACTION_VIEW, url.toUri())

    /**
     * ✅ No resolveActivity() check first: on Android 11+ package visibility hid every browser from it even
     * with a <queries> entry, so the button never showed. Starting it and catching the failure works everywhere.
     */
    private fun openTrailer(url: String) {
        try {
            startActivity(trailerIntent(url))
        } catch (_: ActivityNotFoundException) {
            browseHost.showMessage("No app can play the trailer")
        }
    }

    private fun requestMovie() {
        val d = details ?: return
        val sub = quotaPart()?.let { "${it.remaining} of ${it.limit} left" }
        browseHost.showOptions("Request ${d.title.title}?", listOf(PanelOption("Request", sub), PanelOption("Not now"))) { i ->
            if (i == 0) submit(null)
        }
    }

    private fun requestSeasons() {
        val d = details ?: return
        if (settings?.partialRequests == false) {
            // Seerr only takes whole shows here.
            browseHost.showOptions("Request ${d.title.title}?", listOf(PanelOption("Request every season"), PanelOption("Not now"))) { i ->
                if (i == 0) submit(null)
            }
            return
        }
        val seasons = shownSeasons(d)
        val requestable = requestableSeasons(d).mapTo(HashSet()) { it.number }
        val requested = requestedSeasons(d)
        val rows = seasons.map { s ->
            ChecklistRow(
                label = s.name.takeIf { it.isNotBlank() } ?: "Season ${s.number}",
                sub = when {
                    s.status == MediaStatus.AVAILABLE -> "On Plex"
                    s.status == MediaStatus.PARTIALLY_AVAILABLE ->
                        plexEpisodes?.get(s.number)?.size?.let { "$it of ${s.episodeCount} episodes on Plex" } ?: "Partly on Plex"
                    s.number in requested -> "Requested · " + SeerrCards.requestStatusText(requested.getValue(s.number))
                    else -> seasonSub(s)
                },
                enabled = s.number in requestable
            )
        }
        val initial = seasons.indices.filter { seasons[it].number in requestable }.toSet()
        browseHost.showChecklist(
            title = "Request ${d.title.title}",
            rows = rows,
            selected = initial,
            action = { picked ->
                when (picked.size) {
                    0 -> "Request…"
                    1 -> "Request ${rows[picked.first()].label}"
                    else -> "Request ${picked.size} seasons"
                } + (quotaPart()?.let { " (${it.remaining} left)" } ?: "")
            }
        ) { picked -> submit(picked.map { seasons[it].number }.sorted()) }
    }

    private fun seasonSub(s: SeerrSeason): String {
        val air = s.airDate?.let { runCatching { LocalDate.parse(it.take(10)) }.getOrNull() }
        return when {
            air != null && air.isAfter(LocalDate.now()) -> "Starts ${air.year}"
            s.episodeCount > 0 -> "${s.episodeCount} episode${if (s.episodeCount == 1) "" else "s"}"
            else -> "Not announced"
        }
    }

    /** Request the movie, or [seasons] of the show (null: all of it). */
    private fun submit(seasons: List<Int>?) {
        val d = details ?: return
        val user = me ?: return
        busy = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val r = withContext(Dispatchers.IO) { seerr.request(d.title, seasons) }
                val approved = r?.status == RequestStatus.APPROVED || user.autoApproves(isMovie)
                val what = seasons?.let { SeerrCards.seasonsLabel(it) } ?: d.title.title
                browseHost.showMessage("Requested $what · ${if (approved) "on its way" else "waiting for approval"}")
                load(focus = false)
            } catch (c: CancellationException) {
                throw c
            } catch (e: SeerrException) {
                browseHost.showMessage("Seerr: ${e.message}")
            } catch (t: Throwable) {
                Log.w(TAG, "Request failed", t)
                browseHost.showMessage("Couldn't reach Seerr")
            } finally {
                busy = false
            }
        }
    }

    /** Approve / decline / cancel, per request, in the side panel. */
    private fun manageRequests() {
        val d = details ?: return
        val user = me ?: return
        val rows = ArrayList<Pair<PanelOption, () -> Unit>>()
        for (r in manageableRequests(d)) {
            val what = listOfNotNull(
                if (isMovie) null else SeerrCards.seasonsLabel(r.seasons),
                r.requestedByName?.let { if (r.requestedById == user.id) "you" else it },
                r.createdAt?.let(SeerrCards::ago)
            ).joinToString(" · ")
            if (user.canManageRequests && r.status == RequestStatus.PENDING) {
                rows += PanelOption("Approve", what) to { change(r, "Approved") { seerr.setApproved(r, true) } }
                rows += PanelOption("Decline", what) to { change(r, "Declined") { seerr.setApproved(r, false) } }
            }
            val cancel = if (r.requestedById == user.id && r.status == RequestStatus.PENDING) "Cancel request" else "Remove request"
            rows += PanelOption(cancel, listOf(what, SeerrCards.requestStatusText(r)).filter { it.isNotBlank() }.joinToString(" · ")) to
                    { change(r, if (cancel == "Cancel request") "Request cancelled" else "Request removed") { seerr.cancel(r) } }
        }
        if (rows.isEmpty()) return
        browseHost.showOptions("Requests for ${d.title.title}", rows.map { it.first }) { i -> rows.getOrNull(i)?.second?.invoke() }
    }

    private fun change(r: SeerrRequest, done: String, call: () -> Unit) {
        busy = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { call() }
                browseHost.showMessage(done)
                Log.i(TAG, "$done: request ${r.id}")
                load(focus = false)
            } catch (c: CancellationException) {
                throw c
            } catch (e: SeerrException) {
                browseHost.showMessage("Seerr: ${e.message}")
            } catch (t: Throwable) {
                Log.w(TAG, "Request change failed", t)
                browseHost.showMessage("Couldn't reach Seerr")
            } finally {
                busy = false
            }
        }
    }
}
