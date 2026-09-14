package com.example.plexsync.ui.library

import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.os.bundleOf
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.LibraryQuery
import com.example.plexsync.MediaPagingAdapter
import com.example.plexsync.PlexGenre
import com.example.plexsync.PlexItem
import com.example.plexsync.PlexRepository
import com.example.plexsync.R
import com.example.plexsync.clickOnDpadCenter
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.PlaybackAwareScreen
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.CardSizes
import com.example.plexsync.ui.common.tuneForCardGrid
import com.example.plexsync.ui.common.playPartlyWatched
import com.example.plexsync.ui.home.HubRow
import com.example.plexsync.ui.home.HubRowAdapter
import com.example.plexsync.ui.common.TvGridLayoutManager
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
class LibraryFragment : Fragment(), PlaybackAwareScreen {

    companion object {
        private const val ARG_KEY = "sectionKey"
        private const val ARG_TITLE = "sectionTitle"
        private const val ARG_TYPE = "sectionType"

        fun newInstance(key: String, title: String, type: String) = LibraryFragment().apply {
            arguments = bundleOf(ARG_KEY to key, ARG_TITLE to title, ARG_TYPE to type)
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

    private lateinit var list: RecyclerView
    private lateinit var alphaStrip: LinearLayout
    private lateinit var status: TextView
    private lateinit var layoutManager: GridLayoutManager
    private lateinit var header: HeaderAdapter
    private lateinit var hubs: HubRowAdapter
    private lateinit var grid: MediaPagingAdapter

    private var query = LibraryQuery()
    private var genres: List<PlexGenre>? = null
    private var pagingJob: Job? = null
    private var hubsJob: Job? = null
    private var countText = ""
    private var focusFirstAfterLoad = false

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

        header = HeaderAdapter()
        hubs = HubRowAdapter(
            server = { browseHost.server },
            onItemClick = ::onHubItemClick,
            scale = { CardSizes.scale(cardSize) }
        )
        grid = MediaPagingAdapter(
            server = { browseHost.server },
            onClick = { item, _ -> browseHost.openDetails(item) },
            onFocused = {},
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
        list.doOnLayout { layoutManager.spanCount = columnsFor(cardSize) }

        observeLoadState()
        buildAlphaStrip()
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
                        is LoadState.Error -> status.text = "Couldn't load: ${r.error.message ?: "error"}"
                        is LoadState.NotLoading -> {
                            val n = grid.itemCount
                            countText = if (n > 0) "$n ${noun(n)}" else ""
                            header.refresh()
                            status.text = when {
                                n > 0 -> ""
                                query == LibraryQuery() -> "This library is empty."
                                else -> "Nothing matches these filters."
                            }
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
        val server = browseHost.server ?: return
        pagingJob?.cancel()
        countText = ""
        header.refresh()
        list.scrollToPosition(0)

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
        val server = browseHost.server ?: return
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
                            wide = items.first().type == "episode"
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
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = true)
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
        val server = browseHost.server ?: return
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

    // ------------------- card size -------------------

    private fun columnsFor(size: Int): Int = CardSizes.columns(resources, list.width - list.paddingStart - list.paddingEnd, size)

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
        renderFilters()
        focusFirstAfterLoad = true
        loadHubs()
        loadPaged()
    }

    private fun renderFilters() {
        header.refresh()
        alphaStrip.visibility = if (query.isTitleSort) View.VISIBLE else View.GONE
    }

    // ------------------- A–Z -------------------

    private fun buildAlphaStrip() {
        val ctx = requireContext()
        alphaStrip.removeAllViews()
        for (letter in LETTERS) {
            val tv = TextView(ctx).apply {
                text = letter
                gravity = Gravity.CENTER
                textSize = 11f
                setTextColor(ContextCompat.getColorStateList(ctx, R.color.list_row_text))
                setBackgroundResource(R.drawable.list_row)
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true
                setOnClickListener { jumpToLetter(letter) }
                clickOnDpadCenter()
            }
            alphaStrip.addView(tv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun jumpToLetter(letter: String) {
        val server = browseHost.server ?: return
        val q = query
        viewLifecycleOwner.lifecycleScope.launch {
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
                if (q == query) focusGridPosition(index)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "A-Z jump failed", t)
            }
        }
    }

    /** Scroll to and focus grid item [pos] (a position within the grid, not the whole list). */
    private fun focusGridPosition(pos: Int) {
        val absolute = rowsAboveGrid + pos
        layoutManager.scrollToPositionWithOffset(absolute, 0)

        fun tryFocus(attempt: Int) {
            val vh = list.findViewHolderForAdapterPosition(absolute)
            when {
                vh != null -> vh.itemView.requestFocus()
                attempt < 10 -> list.postOnAnimation { tryFocus(attempt + 1) }
                else -> list.requestFocus()
            }
        }
        list.postOnAnimation { tryFocus(0) }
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

            init {
                chipSort.setOnClickListener { onSortClick() }
                chipWatched.setOnClickListener { onWatchedClick() }
                chipGenre.setOnClickListener { onGenreClick() }
                chipSize.setOnClickListener { onSizeClick() }
                for (chip in listOf(chipSort, chipWatched, chipGenre, chipSize)) chip.clickOnDpadCenter()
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
