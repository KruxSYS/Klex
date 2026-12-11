package com.kruxsys.klex.ui.search

import android.util.Log
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.getSystemService
import androidx.core.view.doOnLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.merge.CopyChooser
import com.kruxsys.klex.merge.MediaMerge
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.OfflineText
import com.kruxsys.klex.seerr.MediaStatus
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.CardAdapter
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.tuneForCardGrid
import com.kruxsys.klex.ui.ResizeAwareScreen
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.seerr.SeerrCards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Server-side search across movie and TV libraries, as you type. Under the library's results, titles
 * Seerr knows that aren't on Plex yet ("Not in your library"), which open their Seerr page to request.
 */
class SearchFragment : Fragment(), ResizeAwareScreen, BackAwareScreen {

    private lateinit var input: EditText
    private lateinit var results: RecyclerView
    private lateinit var status: TextView
    private lateinit var adapter: CardAdapter
    private lateinit var episodesHeader: HeaderAdapter
    private lateinit var episodeAdapter: CardAdapter
    private lateinit var seerrHeader: HeaderAdapter
    private lateinit var seerrAdapter: CardAdapter
    private var searchJob: Job? = null
    private var lastQuery = ""
    private lateinit var layoutManager: GridLayoutManager

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_search, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        input = view.findViewById(R.id.searchInput)
        results = view.findViewById(R.id.results)
        status = view.findViewById(R.id.searchStatus)

        layoutManager = GridLayoutManager(requireContext(), 5)
        results.layoutManager = layoutManager
        results.itemAnimator = null
        results.tuneForCardGrid()
        val size = browseHost.prefs.cardSize
        results.doOnLayout { applyColumns() }
        adapter = CardAdapter(
            wide = false,
            server = { browseHost.server },
            onClick = { browseHost.openDetails(it) },
            scale = { CardSizes.scale(size) }
        )
        episodesHeader = HeaderAdapter("Episodes")
        episodeAdapter = CardAdapter(
            wide = false,
            server = { browseHost.server },
            onClick = { browseHost.openDetails(it) },
            scale = { CardSizes.scale(size) }
        )
        seerrHeader = HeaderAdapter("Not in your library · request it")
        seerrAdapter = CardAdapter(
            wide = false,
            server = { null },
            onClick = { item -> SeerrCards.titleKey(item)?.let { (type, id) -> browseHost.openSeerrDetails(type, id) } },
            scale = { CardSizes.scale(size) }
        )
        results.adapter = ConcatAdapter(adapter, episodesHeader, episodeAdapter, seerrHeader, seerrAdapter)
        // The headings span the grid.
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                val episodesAt = adapter.itemCount
                val seerrAt = episodesAt + episodesHeader.itemCount + episodeAdapter.itemCount
                val heading = (episodesHeader.shown && position == episodesAt) || (seerrHeader.shown && position == seerrAt)
                return if (heading) layoutManager.spanCount else 1
            }
        }

        status.text = if (browseHost.isOffline) OfflineText.MESSAGE else "Type to search your libraries"

        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = scheduleSearch(s?.toString().orEmpty(), SEARCH_DEBOUNCE_MS)
        })

        input.setOnEditorActionListener { _, actionId, event ->
            val isSearch = actionId == EditorInfo.IME_ACTION_SEARCH ||
                    (event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
            if (!isSearch) return@setOnEditorActionListener false
            scheduleSearch(input.text.toString(), 0)
            hideKeyboard()
            // Hand the remote to the results once the keyboard has gone.
            results.removeCallbacks(focusFirstResult)
            results.postDelayed(focusFirstResult, 250)
            true
        }

        // From a cast card: that person's titles, without the keyboard.
        val person = arguments?.getString(ARG_PERSON)
        if (person != null) {
            if (savedInstanceState == null || adapter.itemCount == 0) showPerson(person, arguments?.getString(ARG_ACTOR))
            return
        }

        // Open ready to type.
        input.post {
            // ✅ context, not requireContext(): this can run after the screen was left (it threw).
            val ctx = context ?: return@post
            input.requestFocus()
            ctx.getSystemService<InputMethodManager>()?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /**
     * BACK below the first row of results goes back up to the first result before the menu opens
     * (or, for a person's titles, before returning to Details).
     */
    override fun onBackPressed(): Boolean {
        if (DeviceProfile.isTouch(requireContext())) return false
        val focus = view?.findFocus() ?: return false
        val item = results.findContainingItemView(focus) ?: return false
        if (results.getChildAdapterPosition(item) < layoutManager.spanCount) return false
        results.scrollToPosition(0)
        results.removeCallbacks(focusFirstResult)
        results.post(focusFirstResult)
        return true
    }

    private val focusFirstResult = Runnable {
        if (view == null) return@Runnable
        // The first card: position 0, or just past the Episodes heading when only episodes matched.
        (0..1).firstNotNullOfOrNull { results.findViewHolderForAdapterPosition(it)?.itemView?.takeIf { v -> v.isFocusable } }
            ?.requestFocus()
    }

    /** Movies and shows first, then the episodes under their own heading (SearchResults). */
    private fun showResults(found: List<PlexItem>) {
        val grouped = SearchResults.group(found)
        adapter.submitList(grouped.titles)
        episodesHeader.shown = grouped.episodes.isNotEmpty()
        episodeAdapter.submitList(grouped.episodes)
    }

    override fun onDestroyView() {
        results.removeCallbacks(focusFirstResult)
        hideKeyboard()
        super.onDestroyView()
    }

    private fun scheduleSearch(raw: String, debounceMs: Long) {
        val q = raw.trim()
        if (q == lastQuery && debounceMs > 0) return
        lastQuery = q

        searchJob?.cancel()
        if (q.isEmpty()) {
            showResults(emptyList())
            showSeerr(emptyList())
            status.text = "Type to search your libraries"
            return
        }

        // Every source that loaded (2.7.0); a single one searches as before.
        val servers = browseHost.sourceStates.filter { it.ready }.mapNotNull { it.server }.ifEmpty { listOfNotNull(browseHost.server) }
        if (servers.isEmpty()) {
            if (browseHost.isOffline) status.text = OfflineText.MESSAGE
            return
        }
        val prefs = browseHost.prefs
        val order = browseHost.sourceStates.map { it.source.id }
        val seerr = browseHost.seerr
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(debounceMs)
            status.text = "Searching…"
            // Seerr in parallel; quietly nothing when it fails or this user isn't a Seerr user.
            val requestable = async(Dispatchers.IO) {
                runCatching { seerr.search(q).items }.getOrNull().orEmpty().filter { seerr.statusOf(it) != MediaStatus.AVAILABLE }
            }
            var found = emptyList<PlexItem>()
            var failed = false
            try {
                found = withContext(Dispatchers.IO) { searchAll(servers, q, prefs.preferredSources, order) }
                showResults(found)
                if (found.isNotEmpty()) status.text = ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                failed = true
                status.text = "Search failed: ${t.message ?: "error"}"
            }
            val more = requestable.await()
            showSeerr(more.map { SeerrCards.item(it, seerr.statusOf(it)) })
            if (found.isEmpty() && !failed) status.text = if (more.isEmpty()) "Nothing matching “$q”" else ""
        }
    }

    /**
     * [q] on every server at once (each within [SOURCE_TIMEOUT_MS]; ✅ one that's down is skipped, not
     * waited out), copies of one title shown once ([MediaMerge]). Throws only when every server failed.
     */
    private suspend fun searchAll(servers: List<PlexServer>, q: String, preferred: List<String>, order: List<String>): List<PlexItem> = coroutineScope {
        if (servers.size == 1) return@coroutineScope servers[0].let { browseHost.api.search(it.baseUrl, it.accessToken, q) }
        val api = browseHost.api
        val results = servers.map { srv ->
            async {
                withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                    runCatching { api.search(srv.baseUrl, srv.accessToken, q) }
                        .onFailure { Log.w("PlexSearch", "Search on ${srv.name} failed: ${it.message}") }
                        .getOrNull()
                }
            }
        }.awaitAll()
        if (results.all { it == null }) throw java.io.IOException("no source answered")
        MediaMerge.merge(results.filterNotNull().flatten()) { CopyChooser.choose(it, preferred, order) }
    }

    /**
     * [name]'s titles in the movie and TV libraries (`?actor=` with the Role's id), newest first; a
     * plain search for the name when there's no id or nothing comes back.
     */
    private fun showPerson(name: String, actorId: String?) {
        lastQuery = name
        input.setText(name)
        input.setSelection(name.length)
        // Actor ids belong to one server: the one the cast card came from.
        val server = browseHost.serverById(requireArguments().getString(ARG_PERSON_SERVER)) ?: return
        val sections = browseHost.allSections.filter { it.serverId == server.clientIdentifier && (it.type == "movie" || it.type == "show") }
            .ifEmpty { browseHost.sections.filter { it.type == "movie" || it.type == "show" } }
        searchJob?.cancel()
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            status.text = "Searching…"
            val found = if (actorId == null) emptyList() else withContext(Dispatchers.IO) {
                sections.map { s ->
                    async {
                        runCatching { browseHost.api.fetchActorItems(server.baseUrl, server.accessToken, s.key, actorId) }
                            .onFailure { Log.w("PlexDetails", "Titles with $name in section ${s.key} failed", it) }
                            .getOrNull().orEmpty()
                    }
                }.awaitAll().flatten().distinctBy { it.ratingKey }.sortedByDescending { it.year ?: 0 }
            }
            if (found.isEmpty()) {
                lastQuery = ""
                scheduleSearch(name, 0)
            } else {
                showResults(found)
                status.text = "" // the field shows whose titles these are
            }
            results.removeCallbacks(focusFirstResult)
            results.postDelayed(focusFirstResult, 250)
        }
    }

    private fun showSeerr(items: List<PlexItem>) {
        seerrHeader.shown = items.isNotEmpty()
        seerrAdapter.submitList(items)
    }

    /** The heading above the Seerr results; no row at all while there are none. */
    private class HeaderAdapter(private val text: String) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var shown = false
            set(value) {
                if (field == value) return
                field = value
                if (value) notifyItemInserted(0) else notifyItemRemoved(0)
            }

        override fun getItemCount() = if (shown) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : RecyclerView.ViewHolder(
            LayoutInflater.from(parent.context).inflate(R.layout.row_grid_header, parent, false)
        ) {}

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            (holder.itemView as TextView).text = text
        }
    }

    /** The window changed shape: the results grid fits a different number of columns. */
    override fun onScreenResized() {
        if (view == null) return
        applyColumns()
    }

    private fun applyColumns() {
        val space = results.width - results.paddingStart - results.paddingEnd
        if (space <= 0) return
        layoutManager.spanCount = CardSizes.columns(resources, space, browseHost.prefs.cardSize)
    }

    private fun hideKeyboard() {
        context?.getSystemService<InputMethodManager>()?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    companion object {
        private const val SEARCH_DEBOUNCE_MS = 300L
        private const val ARG_PERSON = "person"
        private const val ARG_ACTOR = "actorId"

        /** Search opened from a cast card (pushed over Details, so BACK returns to it). */
        fun forPerson(name: String, actorId: String?, serverId: String? = null) = SearchFragment().apply {
            arguments = androidx.core.os.bundleOf(ARG_PERSON to name, ARG_ACTOR to actorId, ARG_PERSON_SERVER to serverId)
        }

        private const val ARG_PERSON_SERVER = "personServer"
        private const val SOURCE_TIMEOUT_MS = 10_000L
    }
}
