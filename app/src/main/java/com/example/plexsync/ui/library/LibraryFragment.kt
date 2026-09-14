package com.example.plexsync.ui.library

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.paging.LoadState
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.AlphaAdapter
import com.example.plexsync.LibraryQuery
import com.example.plexsync.MediaPagingAdapter
import com.example.plexsync.PlexGenre
import com.example.plexsync.PlexRepository
import com.example.plexsync.R
import com.example.plexsync.clickOnDpadCenter
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.PlaybackAwareScreen
import com.example.plexsync.ui.browseHost
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One library: filter chips, a paged poster grid, and the A–Z strip (title sort only). */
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
    }

    private val sectionKey get() = requireArguments().getString(ARG_KEY)!!
    private val sectionTitle get() = requireArguments().getString(ARG_TITLE) ?: "Library"
    private val sectionType get() = requireArguments().getString(ARG_TYPE) ?: "movie"

    private lateinit var grid: RecyclerView
    private lateinit var alphaBar: RecyclerView
    private lateinit var status: TextView
    private lateinit var count: TextView
    private lateinit var chipSort: TextView
    private lateinit var chipWatched: TextView
    private lateinit var chipGenre: TextView
    private lateinit var adapter: MediaPagingAdapter

    private var query = LibraryQuery()
    private var genres: List<PlexGenre>? = null
    private var pagingJob: Job? = null
    private var lastFocusedPos = RecyclerView.NO_POSITION
    private var focusFirstAfterLoad = false

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_library, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<TextView>(R.id.libraryTitle).text = sectionTitle
        count = view.findViewById(R.id.libraryCount)
        status = view.findViewById(R.id.libraryStatus)
        grid = view.findViewById(R.id.grid)
        alphaBar = view.findViewById(R.id.alphaBar)
        chipSort = view.findViewById(R.id.chipSort)
        chipWatched = view.findViewById(R.id.chipWatched)
        chipGenre = view.findViewById(R.id.chipGenre)

        setupGrid()
        setupChips()
        setupAlphaBar()
        renderChips()
        loadPaged()
    }

    override fun onPlaybackStopped(lastRatingKey: String?) {
        // Watched state and progress changed; reload around the current position.
        adapter.refresh()
    }

    private fun setupGrid() {
        val lm = GridLayoutManager(requireContext(), 5)
        grid.layoutManager = lm
        grid.itemAnimator = null
        grid.doOnLayout {
            val card = resources.getDimensionPixelSize(R.dimen.card_poster_width) +
                    resources.getDimensionPixelSize(R.dimen.item_gap)
            lm.spanCount = ((it.width - it.paddingStart - it.paddingEnd) / card).coerceAtLeast(2)
        }

        adapter = MediaPagingAdapter(
            server = { browseHost.server },
            onClick = { item, _ -> browseHost.openDetails(item) },
            onFocused = { lastFocusedPos = it }
        )
        grid.adapter = adapter

        viewLifecycleOwner.lifecycleScope.launch {
            adapter.loadStateFlow
                .distinctUntilChangedBy { it.refresh }
                .collectLatest { state ->
                    when (val r = state.refresh) {
                        is LoadState.Loading -> if (adapter.itemCount == 0) status.text = "Loading…"
                        is LoadState.Error -> status.text = "Couldn't load: ${r.error.message ?: "error"}"
                        is LoadState.NotLoading -> {
                            val n = adapter.itemCount
                            count.text = if (n > 0) "$n ${noun(n)}" else ""
                            status.text = if (n == 0) {
                                if (query == LibraryQuery()) "This library is empty." else "Nothing matches these filters."
                            } else ""
                            if (focusFirstAfterLoad && n > 0) {
                                focusFirstAfterLoad = false
                                focusGridPosition(0)
                            }
                        }
                    }
                }
        }
    }

    private fun setupChips() {
        chipSort.setOnClickListener {
            browseHost.showOptions(
                "Sort by",
                SORTS.map { (sort, label) -> PanelOption(label, checked = sort == query.sort) }
            ) { i -> applyQuery(query.copy(sort = SORTS[i].first)) }
        }

        chipWatched.setOnClickListener {
            val opts = listOf(
                PanelOption("All", checked = !query.unwatched && !query.inProgress),
                PanelOption("Unwatched", checked = query.unwatched),
                PanelOption("In progress", checked = query.inProgress)
            )
            browseHost.showOptions("Show", opts) { i ->
                applyQuery(query.copy(unwatched = i == 1, inProgress = i == 2))
            }
        }

        chipGenre.setOnClickListener { pickGenre() }

        for (chip in listOf(chipSort, chipWatched, chipGenre)) chip.clickOnDpadCenter()
    }

    private fun pickGenre() {
        val cached = genres
        if (cached != null) {
            showGenres(cached)
            return
        }
        val server = browseHost.server ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val list = withContext(Dispatchers.IO) {
                    browseHost.api.fetchGenres(server.baseUrl, server.accessToken, sectionKey)
                }
                genres = list
                showGenres(list)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                browseHost.showMessage("Couldn't load genres")
            }
        }
    }

    private fun showGenres(list: List<PlexGenre>) {
        val opts = listOf(PanelOption("All genres", checked = query.genreId == null)) +
                list.map { PanelOption(it.title, checked = it.id == query.genreId) }
        browseHost.showOptions("Genre", opts) { i ->
            applyQuery(query.copy(genreId = if (i == 0) null else list[i - 1].id))
        }
    }

    private fun applyQuery(newQuery: LibraryQuery) {
        if (newQuery == query) return
        query = newQuery
        renderChips()
        focusFirstAfterLoad = true
        loadPaged()
    }

    private fun renderChips() {
        chipSort.text = "Sort: ${SORTS.firstOrNull { it.first == query.sort }?.second ?: "Title"}"
        chipWatched.text = when {
            query.unwatched -> "Unwatched"
            query.inProgress -> "In progress"
            else -> "All"
        }
        chipWatched.isActivated = query.unwatched || query.inProgress
        chipGenre.text = genres?.firstOrNull { it.id == query.genreId }?.title ?: if (query.genreId == null) "All genres" else "Genre"
        chipGenre.isActivated = query.genreId != null
        chipSort.isActivated = !query.isTitleSort
        alphaBar.visibility = if (query.isTitleSort) View.VISIBLE else View.GONE
    }

    private fun loadPaged() {
        val server = browseHost.server ?: return
        pagingJob?.cancel()
        lastFocusedPos = RecyclerView.NO_POSITION
        count.text = ""
        grid.scrollToPosition(0)

        pagingJob = viewLifecycleOwner.lifecycleScope.launch {
            PlexRepository(browseHost.api)
                .pagedSection(server.baseUrl, server.accessToken, sectionKey, query)
                .collectLatest { adapter.submitData(it) }
        }
    }

    private fun setupAlphaBar() {
        alphaBar.layoutManager = LinearLayoutManager(requireContext())
        alphaBar.adapter = AlphaAdapter(LETTERS) { letter -> jumpToLetter(letter) }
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

    private fun focusGridPosition(pos: Int) {
        val lm = grid.layoutManager as GridLayoutManager
        lm.scrollToPositionWithOffset(pos, 0)

        fun tryFocus(attempt: Int) {
            val vh = grid.findViewHolderForAdapterPosition(pos)
            when {
                vh != null -> vh.itemView.requestFocus()
                attempt < 10 -> grid.postOnAnimation { tryFocus(attempt + 1) }
                else -> grid.requestFocus()
            }
        }
        grid.postOnAnimation { tryFocus(0) }
    }

    private fun noun(n: Int): String = when (sectionType) {
        "show" -> if (n == 1) "show" else "shows"
        "movie" -> if (n == 1) "movie" else "movies"
        else -> if (n == 1) "item" else "items"
    }
}
