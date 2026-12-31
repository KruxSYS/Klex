package com.kruxsys.klex.ui.library

import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.MediaPagingAdapter
import com.kruxsys.klex.PlexGenre
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexRepository
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.playback.Fader
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.ResizeAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.GridOnKeyline
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.tuneForCardGrid
import com.kruxsys.klex.ui.common.playPartlyWatched
import com.kruxsys.klex.ui.home.HubRow
import com.kruxsys.klex.ui.home.HubRowAdapter
import com.kruxsys.klex.ui.common.TvGridLayoutManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One library as a single scrolling page: title and filter chips, this library's Continue Watching
 * and Recently Added rows (unfiltered only), then the paged poster grid. The A–Z strip (title sort
 * only) sits fixed on the right.
 */
class LibraryFragment : Fragment(), PlaybackAwareScreen, ResizeAwareScreen, BackAwareScreen {

    companion object {
        private const val ARG_KEY = "sectionKey"
        private const val ARG_TITLE = "sectionTitle"
        private const val ARG_TYPE = "sectionType"
        private const val ARG_SERVER = "sectionServer"

        /** How long an A-Z jump keeps re-asserting its position while pages load around it. */
        private const val JUMP_HOLD_MS = 4000L

        fun newInstance(key: String, title: String, type: String, serverId: String? = null) = LibraryFragment().apply {
            arguments = bundleOf(ARG_KEY to key, ARG_TITLE to title, ARG_TYPE to type, ARG_SERVER to serverId)
        }

        private val SORTS = listOf(
            LibraryQuery.SORT_TITLE to "Title",
            LibraryQuery.SORT_ADDED to "Recently added",
            LibraryQuery.SORT_YEAR to "Release year",
            LibraryQuery.SORT_RATING to "Rating"
        )
        private val LETTERS = listOf("#") + ('A'..'Z').map { it.toString() }

        /**
         * Which of a library's hubs to show above the grid: Continue Watching / On Deck and Recently
         * Added. (The web player also matches plain "recently", which pulls in Recently Watched.)
         */
        private val SECTION_HUBS = Regex("continue|ondeck|inprogress|recentlyadded", RegexOption.IGNORE_CASE)
        private val RESUME_HUBS = Regex("continue|ondeck|inprogress", RegexOption.IGNORE_CASE)
        private const val MAX_SECTION_HUBS = 3
        private val BROWSABLE = setOf("movie", "show", "season", "episode")
    }

    private val sectionKey get() = requireArguments().getString(ARG_KEY)!!
    private val sectionTitle get() = requireArguments().getString(ARG_TITLE) ?: "Library"
    private val sectionType get() = requireArguments().getString(ARG_TYPE) ?: "movie"

    /** The library's own server (several sources are signed in); the current one for older arguments. */
    private val libraryServer get() = browseHost.serverById(requireArguments().getString(ARG_SERVER))

    private lateinit var list: RecyclerView
    private lateinit var alphaStrip: LetterStrip
    /** Touch only: the floating back-to-top button. */
    private lateinit var backToTop: View
    private var backToTopShown = false
    /** The strip's letter views, in [LETTERS] order. */
    private val letterViews = ArrayList<TextView>(LETTERS.size)
    /** The highlighted (current) letter, or null for none. */
    private var shownLetter: Char? = null
    /** Until when an A–Z pick keeps its letter highlighted, whatever the paging does meanwhile. */
    private var letterLockUntil = 0L
    /** The last A–Z jump's target (grid index); its letter is current while it's on screen and the user hasn't moved. */
    private var letterAnchor: Int? = null
    private var letterUpdatePosted = false
    private val releaseLetterLock = Runnable {
        letterLockUntil = 0L
        updateCurrentLetter()
    }
    /** The grid position an A-Z jump is holding, and until when. */
    private var jumpTarget: Int? = null
    private var jumpHoldUntil = 0L
    private lateinit var status: StatusView
    private lateinit var layoutManager: TvGridLayoutManager
    private lateinit var header: HeaderAdapter
    private lateinit var hubs: HubRowAdapter
    private lateinit var grid: MediaPagingAdapter

    private var query = LibraryQuery()
    private var genres: List<PlexGenre>? = null
    private var pagingJob: Job? = null
    private var hubsJob: Job? = null
    private var countText = ""
    private var focusFirstAfterLoad = false
    private var randomJob: Job? = null
    /** The last Random pick's place in the current list, so the next one is a different title. */
    private var lastRandom: Int? = null

    /** This library's card size: its own choice, else the one from Settings (CardSizes index). */
    private val cardSize: Int get() = browseHost.prefs.libraryCardSize(sectionKey) ?: browseHost.prefs.cardSize

    /** Rows above the grid (header + hub rows); grid positions are offset by this in the list. */
    private val rowsAboveGrid: Int get() = header.itemCount + hubs.itemCount

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_library, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        list = view.findViewById(R.id.libraryList)
        alphaStrip = view.findViewById(R.id.alphaStrip)
        status = view.findViewById(R.id.libraryStatus)
        backToTop = view.findViewById(R.id.backToTop)
        // ✅ TV never shows it, and it must never take D-pad focus there (BACK goes to the top instead).
        backToTop.isFocusable = false
        backToTop.setOnClickListener { scrollToTop(focusSort = false) }
        backToTopShown = false

        header = HeaderAdapter()
        hubs = HubRowAdapter(
            server = { libraryServer },
            onItemClick = ::onHubItemClick,
            scale = { CardSizes.scale(cardSize) }
        )
        grid = MediaPagingAdapter(
            server = { libraryServer },
            onClick = { item, _ -> browseHost.openDetails(item) },
            // TV: focus moving off a jump's target is the user moving on; the grid decides the letter again.
            onFocused = { pos -> if (letterAnchor != null && pos != letterAnchor) letterAnchor = null },
            scale = { CardSizes.scale(cardSize) }
        )

        layoutManager = TvGridLayoutManager(requireContext(), 5, gridStart = { rowsAboveGrid }).apply {
            spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
                // Header and hub rows take the full width; posters take one column each.
                override fun getSpanSize(position: Int) = if (position < rowsAboveGrid) spanCount else 1
            }
        }
        list.layoutManager = layoutManager
        list.adapter = ConcatAdapter(header, hubs, grid)
        list.itemAnimator = null
        list.tuneForCardGrid()
        list.addItemDecoration(GridOnKeyline(resources.getDimensionPixelSize(R.dimen.card_ring_inset)) { it >= rowsAboveGrid })
        layoutManager.fit = { layoutManager.spanCount = columnsFor(cardSize) }

        list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                // The user taking hold of the list always wins over a pending jump.
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    jumpTarget = null
                    letterAnchor = null
                    unlockLetter()
                }
            }

            // Also called with (0, 0) after any layout that changes what's on screen: jumps, resizes.
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateCurrentLetter()
                updateBackToTop()
            }
        })

        grid.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
            override fun onItemRangeChanged(positionStart: Int, itemCount: Int) {
                holdJumpTarget()
                postLetterUpdate()
            }
            override fun onItemRangeInserted(positionStart: Int, itemCount: Int) {
                holdJumpTarget()
                postLetterUpdate()
            }
            override fun onItemRangeRemoved(positionStart: Int, itemCount: Int) = postLetterUpdate()
        })

        observeLoadState()
        buildAlphaStrip()
        if (DeviceProfile.isTouch(requireContext())) letLettersSlide(view.findViewById(R.id.letterBubble))
        renderFilters()
        loadHubs()
        loadPaged()
    }

    override fun onPlaybackStopped(lastRatingKey: String?) {
        // Watched state and progress changed.
        grid.refresh()
        loadHubs()
    }

    // ------------------- data -------------------

    private fun observeLoadState() {
        viewLifecycleOwner.lifecycleScope.launch {
            grid.loadStateFlow
                .distinctUntilChangedBy { it.refresh }
                .collectLatest { state ->
                    when (val r = state.refresh) {
                        is LoadState.Loading -> if (grid.itemCount == 0) status.text = "Loading…"
                        is LoadState.Error -> status.showError("Couldn't load this library: ${ErrorText.describe(r.error)}") {
                            status.text = "Loading…"
                            focusFirstAfterLoad = true
                            grid.retry()
                        }
                        is LoadState.NotLoading -> {
                            val n = grid.itemCount
                            countText = if (n > 0) "$n ${noun(n)}" else ""
                            header.refresh()
                            status.text = when {
                                n > 0 -> ""
                                query == LibraryQuery() -> "This library is empty."
                                else -> "Nothing matches these filters."
                            }
                            postLetterUpdate()
                            if (focusFirstAfterLoad && n > 0) {
                                focusFirstAfterLoad = false
                                focusGridPosition(0)
                            }
                        }
                    }
                }
        }
    }

    private fun loadPaged() {
        val server = libraryServer ?: return
        pagingJob?.cancel()
        countText = ""
        header.refresh()
        list.scrollToPosition(0)
        // A new sort or filter: the old letter means nothing until the first page lands.
        unlockLetter(recompute = false)
        letterAnchor = null
        showLetter(null)

        pagingJob = viewLifecycleOwner.lifecycleScope.launch {
            PlexRepository(browseHost.api)
                .pagedSection(server.baseUrl, server.accessToken, sectionKey, query)
                .collectLatest { grid.submitData(it) }
        }
    }

    /** This library's Continue Watching / On Deck / Recently Added rows; hidden while a filter narrows the grid. */
    private fun loadHubs() {
        hubsJob?.cancel()
        if (query != LibraryQuery()) {
            hubs.submitList(emptyList())
            return
        }
        val server = libraryServer ?: return
        hubsJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    browseHost.api.fetchSectionHubs(server.baseUrl, server.accessToken, sectionKey)
                }
                val rows = found
                    .filter { SECTION_HUBS.containsMatchIn(it.identifier.ifBlank { it.key ?: it.title }) }
                    .take(MAX_SECTION_HUBS)
                    .mapNotNull { hub ->
                        val items = hub.items.filter { it.type in BROWSABLE }
                        if (items.isEmpty()) return@mapNotNull null
                        HubRow(
                            id = hub.identifier.ifBlank { hub.key ?: hub.title },
                            title = hub.title,
                            items = items,
                            wide = true
                        )
                    }
                if (query == LibraryQuery()) hubs.submitList(rows)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                // The rows are extras; the grid still works without them.
                Log.w("PlexLibrary", "Library hubs failed", t)
            }
        }
    }

    private fun onHubItemClick(row: HubRow, item: PlexItem) {
        // Continue Watching resumes straight away; everything else opens its details.
        val resumable = RESUME_HUBS.containsMatchIn(row.id) && (item.type == "movie" || item.type == "episode")
        if (resumable) {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = true, serverId = item.serverId, about = ItemTitle.of(item))
        } else {
            browseHost.openDetails(item)
        }
    }

    // ------------------- filters -------------------

    private fun onSortClick() {
        browseHost.showOptions(
            "Sort by",
            SORTS.map { (sort, label) -> PanelOption(label, checked = sort == query.sort) }
        ) { i -> applyQuery(query.copy(sort = SORTS[i].first)) }
    }

    private fun onWatchedClick() {
        val opts = listOf(
            PanelOption("All", checked = !query.unwatched && !query.inProgress),
            PanelOption("Unwatched", checked = query.unwatched),
            PanelOption("In progress", checked = query.inProgress)
        )
        browseHost.showOptions("Show", opts) { i ->
            applyQuery(query.copy(unwatched = i == 1, inProgress = i == 2))
        }
    }

    private fun onGenreClick() {
        val cached = genres
        if (cached != null) {
            showGenres(cached)
            return
        }
        val server = libraryServer ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val found = withContext(Dispatchers.IO) {
                    browseHost.api.fetchGenres(server.baseUrl, server.accessToken, sectionKey)
                }
                genres = found
                showGenres(found)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                browseHost.showMessage("Couldn't load genres")
            }
        }
    }

    private fun showGenres(found: List<PlexGenre>) {
        val opts = listOf(PanelOption("All genres", checked = query.genreId == null)) +
                found.map { PanelOption(it.title, checked = it.id == query.genreId) }
        browseHost.showOptions("Genre", opts) { i ->
            applyQuery(query.copy(genreId = if (i == 0) null else found[i - 1].id))
        }
    }

    // ------------------- random -------------------

    /** Open a random title of this library, among those the filters leave; BACK returns to the chip for another. */
    private fun onRandomClick() {
        if (randomJob?.isActive == true) return
        val server = libraryServer ?: return
        val q = query
        val known = grid.itemCount
        randomJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val pick = withContext(Dispatchers.IO) {
                    RandomPick.pick(known, lastRandom) { start ->
                        browseHost.api.fetchSectionItemsPaged(server.baseUrl, server.accessToken, sectionKey, start, 1, q)
                    }
                }
                // The filters changed, or another screen opened, while it loaded.
                if (q != query || !isVisible) return@launch
                if (pick == null) {
                    browseHost.showMessage("Nothing to pick from here")
                    return@launch
                }
                lastRandom = pick.first
                browseHost.openDetails(pick.second)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w("PlexLibrary", "Random pick failed", t)
                browseHost.showMessage("Couldn't pick a title: ${ErrorText.describe(t)}")
            }
        }
    }

    // ------------------- card size -------------------

    private fun columnsFor(size: Int): Int = CardSizes.columns(resources, layoutManager.width - list.paddingStart - list.paddingEnd, size)

    private fun onSizeClick() {
        val prefs = browseHost.prefs
        val own = prefs.libraryCardSize(sectionKey)
        val perRow = { size: Int -> "${columnsFor(size)} per row" }
        val options = listOf(PanelOption("Default · ${CardSizes.label(prefs.cardSize)}", "From Settings · " + perRow(prefs.cardSize), checked = own == null)) +
                CardSizes.LABELS.mapIndexed { i, label -> PanelOption(label, perRow(i), checked = own == i) }
        browseHost.showOptions("Card size", options) { i ->
            val pick = if (i == 0) null else i - 1
            if (pick == own) return@showOptions
            prefs.setLibraryCardSize(sectionKey, pick)
            applyCardSize()
        }
    }

    /** The window changed shape: the A–Z strip may have room now, or none (the columns follow by themselves). */
    override fun onScreenResized() {
        if (view != null) renderFilters()
    }

    /** Re-lay the grid and rows at the new size; the header (and the focused chip) stays bound. */
    private fun applyCardSize() {
        header.refresh()
        layoutManager.spanCount = columnsFor(cardSize)
        grid.notifyItemRangeChanged(0, grid.itemCount)
        hubs.notifyItemRangeChanged(0, hubs.itemCount)
    }

    private fun applyQuery(newQuery: LibraryQuery) {
        if (newQuery == query) return
        query = newQuery
        lastRandom = null
        renderFilters()
        focusFirstAfterLoad = true
        loadHubs()
        loadPaged()
    }

    private fun renderFilters() {
        header.refresh()
        // Title sort is what the strip jumps within; show_alpha_strip drops it where the 27 letters
        // would be too small to hit (a phone in landscape).
        val room = resources.getBoolean(R.bool.show_alpha_strip)
        val strip = query.isTitleSort && room
        alphaStrip.visibility = if (strip) View.VISIBLE else View.GONE
        if (DeviceProfile.isTouch(requireContext())) {
            // The strip is the margin while it is there.
            list.updatePaddingRelative(end = resources.getDimensionPixelSize(if (strip) R.dimen.library_strip_gap else R.dimen.screen_padding_h))
        }
        updateCurrentLetter()
    }

    // ------------------- A–Z -------------------

    private fun buildAlphaStrip() {
        val ctx = requireContext()
        alphaStrip.removeAllViews()
        letterViews.clear()
        shownLetter = null
        for (letter in LETTERS) {
            val tv = TextView(ctx).apply {
                text = letter
                gravity = Gravity.CENTER
                textSize = 11f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(ContextCompat.getColorStateList(ctx, R.color.alpha_letter_text))
                setBackgroundResource(R.drawable.alpha_letter)
                isFocusable = true
                // ✅ Single tap. Focusable in touch mode spends the first tap taking focus, so every
                // letter (and every filter chip) needed pressing twice on a phone.
                isFocusableInTouchMode = resources.getBoolean(R.bool.focus_in_touch_mode)
                isClickable = true
                setOnClickListener { jumpToLetter(letter) }
                clickOnDpadCenter()
            }
            letterViews.add(tv)
            alphaStrip.addView(tv, LinearLayout.LayoutParams(resources.getDimensionPixelSize(R.dimen.alpha_strip_width), 0, 1f))
        }
    }

    /** Touch: a finger on the strip shows the letter beside it, large, and the jump follows when it lifts. */
    private fun letLettersSlide(bubble: TextView) {
        val fader = Fader(bubble)
        alphaStrip.onSlide = { index, y ->
            if (index == null) fader.hide() else {
                bubble.text = LETTERS[index]
                // The list's frame and the strip share a top
                bubble.translationY = (y - bubble.layoutParams.height / 2f).coerceIn(0f, (alphaStrip.height - bubble.layoutParams.height).toFloat().coerceAtLeast(0f))
                fader.show()
            }
        }
        alphaStrip.onPicked = { index -> jumpToLetter(LETTERS[index]) }
    }

    // ------------------- current letter -------------------

    /** Highlight [letter] on the strip (null: none). Only the old and the new letter change state. */
    private fun showLetter(letter: Char?) {
        if (letter == shownLetter) return
        shownLetter?.let { letterView(it)?.isSelected = false }
        shownLetter = letter
        letter?.let { letterView(it)?.isSelected = true }
    }

    private fun letterView(letter: Char): TextView? = letterViews.getOrNull(LETTERS.indexOf(letter.toString()))

    /**
     * Follow the grid: the letter of the first item on screen. Nothing changes while an A–Z pick
     * holds its letter, or while only placeholders are on screen.
     */
    private fun updateCurrentLetter() {
        if (view == null || alphaStrip.visibility != View.VISIBLE || !query.isTitleSort) return
        if (SystemClock.uptimeMillis() < letterLockUntil) return
        val first = layoutManager.findFirstVisibleItemPosition()
        val last = layoutManager.findLastVisibleItemPosition()
        if (first >= 0 && !LibraryScroll.anchorHolds(first, last, rowsAboveGrid, letterAnchor)) {
            letterAnchor = null
        }
        val pick = LibraryScroll.currentLetter(
            firstVisible = first,
            lastVisible = last,
            rowsAboveGrid = rowsAboveGrid,
            gridCount = grid.itemCount,
            peek = { grid.peek(it) },
            anchor = letterAnchor
        )
        when (pick) {
            LibraryScroll.LetterPick.Clear -> showLetter(null)
            LibraryScroll.LetterPick.Keep -> Unit
            is LibraryScroll.LetterPick.Show -> showLetter(pick.letter)
        }
    }

    /** Pages land in bursts; one update after them is enough. */
    private fun postLetterUpdate() {
        if (letterUpdatePosted || view == null) return
        letterUpdatePosted = true
        list.post {
            letterUpdatePosted = false
            updateCurrentLetter()
        }
    }

    /** Keep the picked letter highlighted until [until] (uptime), then follow the grid again. */
    private fun lockLetter(until: Long) {
        letterLockUntil = maxOf(letterLockUntil, until)
        list.removeCallbacks(releaseLetterLock)
        list.postDelayed(releaseLetterLock, (letterLockUntil - SystemClock.uptimeMillis()).coerceAtLeast(0L))
    }

    private fun unlockLetter(recompute: Boolean = true) {
        if (letterLockUntil == 0L) return
        letterLockUntil = 0L
        list.removeCallbacks(releaseLetterLock)
        if (recompute) updateCurrentLetter()
    }

    /** The A–Z pick being looked up. ✅ A newer pick replaces it: whichever answered last used to win. */
    private var jumpJob: Job? = null

    private fun jumpToLetter(letter: String) {
        val server = libraryServer ?: return
        val q = query
        // ✅ The picked letter is current at once and stays so while the jump lands: pages loading
        // around the target move the viewport for a moment, and the highlight mustn't flicker with it.
        // When the hold ends the grid decides again, so a letter with no titles shows where it landed.
        showLetter(letter.first())
        lockLetter(SystemClock.uptimeMillis() + JUMP_HOLD_MS)
        jumpJob?.cancel()
        jumpJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val index = withContext(Dispatchers.IO) {
                    browseHost.api.findStartForLetter(
                        serverBaseUrl = server.baseUrl,
                        serverToken = server.accessToken,
                        sectionKey = sectionKey,
                        letter = letter,
                        pageSize = 120,
                        query = q
                    )
                }
                if (q == query) {
                    letterAnchor = index
                    focusGridPosition(index)
                }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "A-Z jump failed", t)
                unlockLetter()
            }
        }
    }

    /**
     * BACK first takes a scrolled library back to its top: touch just scrolls, TV then focuses the
     * Sort chip (from a card, a hub row or the A–Z strip). At the top, or with focus in the menu, it
     * does what it always did (the menu, then Home).
     */
    override fun onBackPressed(): Boolean {
        val touch = DeviceProfile.isTouch(requireContext())
        val focus = if (touch) null else view?.findFocus()
        val focusedItem = focus?.let { list.findContainingItemView(it) }
        val goesUp = LibraryScroll.backGoesToTop(
            isTouch = touch,
            firstVisible = layoutManager.findFirstVisibleItemPosition(),
            focusInScreen = focus != null,
            focusedItemPos = focusedItem?.let { list.getChildAdapterPosition(it) }
        )
        if (!goesUp) return false
        scrollToTop(focusSort = !touch)
        return true
    }

    /**
     * Straight to the top of the library (BACK, or the touch button). ✅ One jump, never a smooth
     * scroll: from deep in a big library that crawls through every row, and each page of placeholders
     * on the way asks Paging for another prepend.
     */
    private fun scrollToTop(focusSort: Boolean) {
        jumpTarget = null
        unlockLetter(recompute = false)
        letterAnchor = null
        list.stopScroll()
        layoutManager.scrollToPositionWithOffset(0, 0)
        setBackToTopShown(false)
        if (!focusSort) return
        fun tryFocus(attempt: Int) {
            val chip = (list.findViewHolderForAdapterPosition(0) as? HeaderAdapter.VH)?.chipSort
            when {
                chip != null && chip.isAttachedToWindow -> chip.requestFocus()
                attempt < 10 -> list.postOnAnimation { tryFocus(attempt + 1) }
            }
        }
        list.post { tryFocus(0) }
    }

    /** Touch: the back-to-top button follows the scroll position (fades; only acts on a change). */
    private fun updateBackToTop() {
        setBackToTopShown(
            LibraryScroll.showBackToTop(
                isTouch = DeviceProfile.isTouch(requireContext()),
                firstVisible = layoutManager.findFirstVisibleItemPosition(),
                rowsAboveGrid = rowsAboveGrid,
                spanCount = layoutManager.spanCount
            )
        )
    }

    private fun setBackToTopShown(show: Boolean) {
        if (show == backToTopShown) return
        backToTopShown = show
        val button = backToTop
        button.animate().cancel()
        if (show) {
            button.alpha = 0f
            button.visibility = View.VISIBLE
            button.animate().alpha(1f).setDuration(150L).start()
        } else {
            button.animate().alpha(0f).setDuration(150L).withEndAction { button.visibility = View.GONE }.start()
        }
    }

    /** Scroll to and focus grid item [pos] (a position within the grid, not the whole list). */
    private fun focusGridPosition(pos: Int) {
        val absolute = rowsAboveGrid + pos
        // The first card right under the title and chips: show those too, not a sliver of them.
        val top = if (pos == 0 && hubs.itemCount == 0) 0 else absolute
        // ✅ Hold the target while the pages around it load. A page landing above the target slides the
        // viewport up onto it; those rows then sit below the loaded window, Paging asks for another
        // page, and an A-Z jump walks the whole library back to 0 one request at a time. Re-pinning
        // after each page breaks that loop. Released as soon as the user scrolls, or after a moment.
        jumpTarget = top
        jumpHoldUntil = SystemClock.uptimeMillis() + JUMP_HOLD_MS
        if (letterLockUntil != 0L) lockLetter(jumpHoldUntil)
        list.stopScroll()
        layoutManager.scrollToPositionWithOffset(top, 0)

        // ✅ Touch stops here. Nothing in the grid is focusable in touch mode, so the retry below
        // always fell through to list.requestFocus(), and that reaches TvGridLayoutManager's
        // requestChildRectangleOnScreen, which smooth-scrolls: an A-Z jump crawled the whole way to
        // the target, the further the letter the longer the crawl.
        if (DeviceProfile.isTouch(requireContext())) return

        fun tryFocus(attempt: Int) {
            // ✅ Not before the list is laid out at its new place: focusing the item where it was before (below the
            // screen, under rows that were just taken out) started a smooth scroll to there, and that went on after
            // the jump. Sorting a library left the focus on a card above the screen.
            val vh = if (list.isLayoutRequested) null else list.findViewHolderForAdapterPosition(absolute)
            when {
                vh != null -> vh.itemView.requestFocus()
                attempt < 10 -> list.postOnAnimation { tryFocus(attempt + 1) }
                else -> list.requestFocus()
            }
        }
        list.postOnAnimation { tryFocus(0) }
    }

    /** Put the viewport back on the letter we jumped to, if a page landing has moved it off. */
    private fun holdJumpTarget() {
        val target = jumpTarget ?: return
        if (SystemClock.uptimeMillis() > jumpHoldUntil) {
            jumpTarget = null
            return
        }
        if (layoutManager.findFirstVisibleItemPosition() == target) return
        list.post {
            if (jumpTarget == target) layoutManager.scrollToPositionWithOffset(target, 0)
        }
    }

    private fun noun(n: Int): String = when (sectionType) {
        "show" -> if (n == 1) "show" else "shows"
        "movie" -> if (n == 1) "movie" else "movies"
        else -> if (n == 1) "item" else "items"
    }

    // ------------------- header row -------------------

    /** The title / count / filter chips row at the top of the list. */
    private inner class HeaderAdapter : RecyclerView.Adapter<HeaderAdapter.VH>() {

        inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.row_library_header, parent, false)
        ) {
            val title: TextView = itemView.findViewById(R.id.libraryTitle)
            val count: TextView = itemView.findViewById(R.id.libraryCount)
            val chipSort: TextView = itemView.findViewById(R.id.chipSort)
            val chipWatched: TextView = itemView.findViewById(R.id.chipWatched)
            val chipGenre: TextView = itemView.findViewById(R.id.chipGenre)
            val chipSize: TextView = itemView.findViewById(R.id.chipSize)
            val chipRandom: TextView = itemView.findViewById(R.id.chipRandom)

            init {
                chipSort.setOnClickListener { onSortClick() }
                chipWatched.setOnClickListener { onWatchedClick() }
                chipGenre.setOnClickListener { onGenreClick() }
                chipSize.setOnClickListener { onSizeClick() }
                chipRandom.setOnClickListener { onRandomClick() }
                for (chip in listOf(chipSort, chipWatched, chipGenre, chipSize, chipRandom)) chip.clickOnDpadCenter()
            }
        }

        private var bound: VH? = null

        override fun getItemCount() = 1

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(parent)

        override fun onBindViewHolder(holder: VH, position: Int) {
            bound = holder
            render(holder)
        }

        override fun onViewRecycled(holder: VH) {
            if (bound === holder) bound = null
        }

        /** Update the header in place (no rebind), so a focused chip keeps focus. */
        fun refresh() {
            bound?.let(::render)
        }

        private fun render(h: VH) {
            h.title.text = sectionTitle
            h.count.text = countText
            h.chipSort.text = "Sort: ${SORTS.firstOrNull { it.first == query.sort }?.second ?: "Title"}"
            h.chipSort.isActivated = !query.isTitleSort
            h.chipWatched.text = when {
                query.unwatched -> "Unwatched"
                query.inProgress -> "In progress"
                else -> "All"
            }
            h.chipWatched.isActivated = query.unwatched || query.inProgress
            h.chipGenre.text = genres?.firstOrNull { it.id == query.genreId }?.title
                ?: if (query.genreId == null) "All genres" else "Genre"
            h.chipGenre.isActivated = query.genreId != null
            h.chipSize.text = "Size: ${CardSizes.label(cardSize)}"
            h.chipSize.isActivated = browseHost.prefs.libraryCardSize(sectionKey) != null
        }
    }
}
