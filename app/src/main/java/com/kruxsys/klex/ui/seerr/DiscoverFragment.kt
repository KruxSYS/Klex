package com.kruxsys.klex.ui.seerr

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import androidx.core.content.getSystemService
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.R
import com.kruxsys.klex.seerr.MediaStatus
import com.kruxsys.klex.seerr.SeerrException
import com.kruxsys.klex.seerr.SeerrNotAUserException
import com.kruxsys.klex.seerr.SeerrNotLinkedException
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.seerr.SeerrRequest
import com.kruxsys.klex.seerr.SeerrSettings
import com.kruxsys.klex.seerr.SeerrTitle
import com.kruxsys.klex.seerr.SeerrUser
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.home.HubRow
import com.kruxsys.klex.ui.home.HubRowAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Discover (Seerr): requests waiting for approval (request managers), your own requests, then Seerr's
 * trending / popular / upcoming lists, each loading more as you reach its end. The search field swaps the
 * rows for matching movies and shows. Any card opens its Seerr page, where it can be requested.
 */
class DiscoverFragment : Fragment(), BackAwareScreen {

    /** One of Seerr's discover lists, as a row that grows a page at a time. */
    private class DiscoverList(val id: String, val title: String) {
        val titles = ArrayList<SeerrTitle>()
        var page = 0
        var totalPages = 1
        var loading = false
    }

    private lateinit var input: EditText
    private lateinit var rows: RecyclerView
    private lateinit var status: StatusView
    private lateinit var adapter: HubRowAdapter

    private val lists = listOf(
        DiscoverList("trending", "Trending"),
        DiscoverList("movies", "Popular movies"),
        DiscoverList("tv", "Popular series"),
        DiscoverList("movies/upcoming", "Upcoming movies"),
        DiscoverList("tv/upcoming", "Upcoming series")
    )
    private var user: SeerrUser? = null
    private var settings: SeerrSettings? = null
    private var mine: List<Pair<SeerrRequest, SeerrTitle>> = emptyList()
    private var pending: List<Pair<SeerrRequest, SeerrTitle>> = emptyList()

    private var query = ""
    private var searchResults: List<SeerrTitle>? = null
    private var searchJob: Job? = null
    private var requestsJob: Job? = null
    /** Focus the first card on the next render: the first load, unless the viewer has moved on. */
    private var focusOnLoad = true
    /** The keyboard's Search was pressed: the results take focus from the search field. */
    private var focusResults = false

    private val seerr get() = browseHost.seerr

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_discover, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        input = view.findViewById(R.id.discoverSearch)
        rows = view.findViewById(R.id.rows)
        status = view.findViewById(R.id.status)
        adapter = HubRowAdapter(
            server = { null },
            onItemClick = { _, item -> open(item) },
            scale = { CardSizes.scale(browseHost.prefs.cardSize) },
            onNearEnd = ::loadMore
        )
        rows.layoutManager = LinearLayoutManager(requireContext())
        rows.adapter = adapter
        rows.itemAnimator = null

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
            focusResults = true
            true
        }

        load()
    }

    override fun onDestroyView() {
        hideKeyboard()
        super.onDestroyView()
    }

    /** Back from a title's page: requests may have changed (badges already follow SeerrApi.statusOf). */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // Back from the link screen with a new (or first) Seerr: start over against it.
        if (!hidden && linkKey() != loadedFor) {
            reset()
            load()
            return
        }
        if (!hidden && user != null) {
            render()
            loadRequests()
        }
    }

    /** BACK clears a search first, back to the rows. */
    override fun onBackPressed(): Boolean {
        if (input.text.isNullOrEmpty()) return false
        input.setText("")
        input.requestFocus()
        return true
    }

    // ------------------- loading -------------------

    /** Which link the rows came from (URL + sign-in method); null when nothing is linked. */
    private var loadedFor: String? = null

    private fun linkKey(): String? = browseHost.prefs.seerrUrl?.let { it + "|" + browseHost.prefs.seerrAuth }

    private fun reset() {
        lists.forEach { it.titles.clear(); it.page = 0; it.totalPages = 1; it.loading = false }
        user = null
        settings = null
        mine = emptyList()
        pending = emptyList()
        searchResults = null
        searchJob?.cancel()
        requestsJob?.cancel()
        focusOnLoad = true
        adapter.submitList(emptyList())
    }

    /** No Seerr linked: say so, with a focused Link button (C10). */
    private fun showUnlinked() {
        hideKeyboard()
        input.visibility = View.GONE
        adapter.submitList(emptyList())
        status.showAction("Link your Seerr server to discover and request titles", getString(R.string.link_action)) {
            browseHost.openLink(LinkService.SEERR)
        }
    }

    private fun load() {
        loadedFor = linkKey()
        if (!seerr.isLinked) {
            showUnlinked()
            return
        }
        input.visibility = View.VISIBLE
        status.text = "Loading…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (me, s) = withContext(Dispatchers.IO) { seerr.me() to seerr.settings() }
                user = me
                settings = s
                coroutineScope {
                    lists.map { list -> async { fetchPage(list) } }.awaitAll()
                }
                render()
                loadRequests()
            } catch (c: CancellationException) {
                throw c
            } catch (e: SeerrNotAUserException) {
                input.visibility = View.GONE
                status.showAction(e.message.orEmpty(), getString(R.string.link_change)) { browseHost.openLink(LinkService.SEERR) }
            } catch (e: SeerrNotLinkedException) {
                showUnlinked()
            } catch (e: SeerrException) {
                showLoadError("Seerr said: ${e.message}")
            } catch (t: Throwable) {
                Log.w(TAG, "Discover failed", t)
                showLoadError("Couldn't reach Seerr (${ErrorText.describe(t)})")
            }
        }
    }

    /**
     * The next page of [list], added to it; false when it failed. Fetched on IO, added on main.
     * ✅ It used to add on the IO thread while render() read the same lists on main
     * (ConcurrentModificationException, half-updated rows); one bad list no longer fails the rest.
     */
    private suspend fun fetchPage(list: DiscoverList): Boolean {
        val page = try {
            withContext(Dispatchers.IO) { seerr.discover(list.id, list.page + 1) }
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.w(TAG, "Discover ${list.id} failed: ${t.message}")
            return false
        }
        val known = list.titles.mapTo(HashSet()) { it.key }
        list.titles += page.items.filter { known.add(it.key) }
        list.page = page.page
        list.totalPages = page.totalPages
        return true
    }

    private fun loadMore(row: HubRow) {
        val list = lists.firstOrNull { it.id == row.id } ?: return
        if (list.loading || list.page >= list.totalPages || searchResults != null) return
        list.loading = true
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                fetchPage(list)
                render()
            } finally {
                list.loading = false
            }
        }
    }

    /** Your requests, and everyone's waiting ones for a request manager, with their titles. */
    private fun loadRequests() {
        val me = user ?: return
        requestsJob?.cancel()
        requestsJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (m, p) = withContext(Dispatchers.IO) {
                    coroutineScope {
                        val mineJob = async { seerr.requests("all", requestedBy = me.id, take = REQUESTS_SHOWN).items }
                        val pendingJob = if (me.canManageRequests) async { seerr.requests("pending", take = REQUESTS_SHOWN).items } else null
                        val mineList = mineJob.await()
                        val pendingList = pendingJob?.await().orEmpty()
                        // Seerr's request list has no titles or posters; each title's page does (and is cached).
                        val titles = (mineList + pendingList)
                            .distinctBy { "${it.mediaType}:${it.tmdbId}" }
                            .map { r -> async { "${r.mediaType}:${r.tmdbId}" to runCatching { seerr.details(r.mediaType, r.tmdbId).title }.getOrNull() } }
                            .awaitAll().toMap()
                        fun withTitles(list: List<SeerrRequest>) = list
                            .mapNotNull { r -> titles["${r.mediaType}:${r.tmdbId}"]?.let { r to it } }
                            .distinctBy { it.second.key }
                        withTitles(mineList) to withTitles(pendingList)
                    }
                }
                mine = m
                pending = p
                render()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Requests failed", t)
            }
        }
    }

    // ------------------- search -------------------

    private fun scheduleSearch(raw: String, debounceMs: Long) {
        val q = raw.trim()
        if (q == query && debounceMs > 0) return
        query = q
        searchJob?.cancel()
        if (q.length < 2) {
            if (searchResults != null) {
                searchResults = null
                render()
            }
            return
        }
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(debounceMs)
            status.text = "Searching…"
            try {
                val found = withContext(Dispatchers.IO) { seerr.search(q).items }
                searchResults = found
                render()
                status.text = if (found.isEmpty()) "Nothing matching “$q”" else ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = "Search failed: ${t.message ?: "error"}"
            }
        }
    }

    // ------------------- rows -------------------

    private fun render() {
        if (view == null) return
        val out = ArrayList<HubRow>()
        val found = searchResults
        if (found != null) {
            val movies = found.filter { it.isMovie }
            val shows = found.filter { !it.isMovie }
            if (movies.isNotEmpty()) out += HubRow("search:movie", "Movies", movies.map(::card), wide = false)
            if (shows.isNotEmpty()) out += HubRow("search:tv", "Series", shows.map(::card), wide = false)
        } else {
            if (pending.isNotEmpty()) {
                out += HubRow("pending", "Waiting for your approval", pending.map { (r, t) -> SeerrCards.item(r, t, showWho = true) }, wide = false)
            }
            if (mine.isNotEmpty()) {
                out += HubRow("mine", "Your requests", mine.map { (r, t) -> SeerrCards.item(r, t, showWho = false) }, wide = false)
            }
            val hideAvailable = settings?.hideAvailable == true
            for (list in lists) {
                val titles = list.titles.filter { !hideAvailable || seerr.statusOf(it) != MediaStatus.AVAILABLE }
                if (titles.isNotEmpty()) out += HubRow(list.id, list.title, titles.map(::card), wide = false)
            }
        }
        val force = focusResults && found != null
        val focus = (focusOnLoad || force) && out.isNotEmpty()
        if (focus) {
            focusOnLoad = false
            focusResults = false
        }
        adapter.submitList(out) {
            if (focus) rows.post { focusFirstCard(force) }
        }
        if (found == null) status.text = if (out.isEmpty()) "Nothing to show from Seerr" else ""
    }

    private fun card(t: SeerrTitle): PlexItem = SeerrCards.item(t, seerr.statusOf(t))

    private fun open(item: PlexItem) {
        val (type, id) = SeerrCards.titleKey(item) ?: return
        browseHost.openSeerrDetails(type, id)
    }

    /**
     * Land on the first card. Unless [force]d, only when nothing has focus yet or it's the empty search
     * field (the activity focuses the first focusable view, the field, when the screen opens).
     */
    private fun focusFirstCard(force: Boolean) {
        val focus = activity?.currentFocus
        if (!force && focus != null && focus.isShown && !(focus === input && input.text.isNullOrEmpty())) return
        // ✅ The field had focus when the screen opened and brought the keyboard up: it must go with
        // the focus, or it stays over the rows while the remote moves between cards.
        hideKeyboard()
        rows.scrollToPosition(0)
        rows.post {
            val rowView = rows.findViewHolderForAdapterPosition(0)?.itemView ?: return@post
            val list = rowView.findViewById<RecyclerView>(R.id.hubItems) ?: return@post
            list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
        }
    }

    /**
     * ✅ The field had focus (keyboard up) when the screen opened; on an error nothing else moves focus,
     * so the keyboard stayed over the message and Retry. It goes, and Retry takes focus.
     */
    private fun showLoadError(message: String) {
        hideKeyboard()
        status.showError(message) { load() }
    }

    private fun hideKeyboard() {
        context?.getSystemService<InputMethodManager>()?.hideSoftInputFromWindow(input.windowToken, 0)
    }

    private companion object {
        const val TAG = "PlexSeerr"
        const val SEARCH_DEBOUNCE_MS = 400L
        const val REQUESTS_SHOWN = 20
    }
}
