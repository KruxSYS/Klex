package com.example.plexsync.ui.search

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
import com.example.plexsync.PlexItem
import com.example.plexsync.R
import com.example.plexsync.seerr.MediaStatus
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.CardAdapter
import com.example.plexsync.ui.common.CardSizes
import com.example.plexsync.ui.common.tuneForCardGrid
import com.example.plexsync.ui.ResizeAwareScreen
import com.example.plexsync.ui.seerr.SeerrCards
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Server-side search across movie and TV libraries, as you type. Under the library's results, titles
 * Seerr knows that aren't on Plex yet ("Not in your library"), which open their Seerr page to request.
 */
class SearchFragment : Fragment(), ResizeAwareScreen {

    private lateinit var input: EditText
    private lateinit var results: RecyclerView
    private lateinit var status: TextView
    private lateinit var adapter: CardAdapter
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
        seerrHeader = HeaderAdapter("Not in your library · request it")
        seerrAdapter = CardAdapter(
            wide = false,
            server = { null },
            onClick = { item -> SeerrCards.titleKey(item)?.let { (type, id) -> browseHost.openSeerrDetails(type, id) } },
            scale = { CardSizes.scale(size) }
        )
        results.adapter = ConcatAdapter(adapter, seerrHeader, seerrAdapter)
        // The heading spans the grid.
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (seerrHeader.shown && position == adapter.itemCount) layoutManager.spanCount else 1
        }

        status.text = "Type to search your libraries"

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

        // Open ready to type.
        input.post {
            // ✅ context, not requireContext(): this can run after the screen was left (it threw).
            val ctx = context ?: return@post
            input.requestFocus()
            ctx.getSystemService<InputMethodManager>()?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private val focusFirstResult = Runnable {
        if (view == null) return@Runnable
        results.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus()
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
            adapter.submitList(emptyList())
            showSeerr(emptyList())
            status.text = "Type to search your libraries"
            return
        }

        val server = browseHost.server ?: return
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
                found = withContext(Dispatchers.IO) { browseHost.api.search(server.baseUrl, server.accessToken, q) }
                adapter.submitList(found)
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

    private companion object {
        const val SEARCH_DEBOUNCE_MS = 300L
    }
}
