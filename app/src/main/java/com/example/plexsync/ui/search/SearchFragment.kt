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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.R
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.CardAdapter
import com.example.plexsync.ui.common.CardSizes
import com.example.plexsync.ui.common.tuneForCardGrid
import com.example.plexsync.ui.ResizeAwareScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Server-side search across movie and TV libraries, as you type. */
class SearchFragment : Fragment(), ResizeAwareScreen {

    private lateinit var input: EditText
    private lateinit var results: RecyclerView
    private lateinit var status: TextView
    private lateinit var adapter: CardAdapter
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
        results.adapter = adapter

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
            results.postDelayed({ results.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }, 250)
            true
        }

        // Open ready to type.
        input.post {
            input.requestFocus()
            requireContext().getSystemService<InputMethodManager>()?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    override fun onDestroyView() {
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
            status.text = "Type to search your libraries"
            return
        }

        val server = browseHost.server ?: return
        searchJob = viewLifecycleOwner.lifecycleScope.launch {
            delay(debounceMs)
            status.text = "Searching…"
            try {
                val found = withContext(Dispatchers.IO) { browseHost.api.search(server.baseUrl, server.accessToken, q) }
                adapter.submitList(found)
                status.text = if (found.isEmpty()) "Nothing matching “$q”" else ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status.text = "Search failed: ${t.message ?: "error"}"
            }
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
