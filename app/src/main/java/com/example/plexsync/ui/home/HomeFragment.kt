package com.example.plexsync.ui.home

import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.PlexItem
import com.example.plexsync.R
import com.example.plexsync.ui.PlaybackAwareScreen
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.CardSizes
import com.example.plexsync.ui.common.playPartlyWatched
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Continue Watching and the server's home hubs (On Deck, Recently Added per library, ...). */
class HomeFragment : Fragment(), PlaybackAwareScreen {

    private lateinit var rows: RecyclerView
    private lateinit var status: TextView
    private lateinit var adapter: HubRowAdapter
    private var loadJob: Job? = null

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        rows = view.findViewById(R.id.rows)
        status = view.findViewById(R.id.status)

        adapter = HubRowAdapter(
            server = { browseHost.server },
            onItemClick = ::onItemClick,
            scale = { CardSizes.scale(browseHost.prefs.cardSize) }
        )
        rows.layoutManager = LinearLayoutManager(requireContext())
        rows.adapter = adapter
        rows.itemAnimator = null

        load()
    }

    override fun onPlaybackStopped(lastRatingKey: String?) = load(quiet = true)

    private fun onItemClick(row: HubRow, item: PlexItem) {
        // Continue Watching resumes straight away; everything else opens its details.
        if (row.id == CONTINUE_ID && (item.type == "movie" || item.type == "episode")) {
            browseHost.playPartlyWatched(item.title, item.ratingKey, item.viewOffsetMs.takeIf { it > 0L }, continueWatching = true)
        } else {
            browseHost.openDetails(item)
        }
    }

    private fun load(quiet: Boolean = false) {
        val server = browseHost.server ?: run {
            status.text = "Loading Plex servers…"
            return
        }
        val api = browseHost.api

        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            if (!quiet) status.text = "Loading…"
            try {
                val (continuing, hubs) = withContext(Dispatchers.IO) {
                    val cw = async { runCatching { api.fetchContinueWatching(server.baseUrl, server.accessToken) }.getOrDefault(emptyList()) }
                    val hb = async { runCatching { api.fetchHomeHubs(server.baseUrl, server.accessToken) }.getOrDefault(emptyList()) }
                    cw.await() to hb.await()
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
                    out.add(HubRow(id, hub.title, items, wide = items.first().type == "episode"))
                }

                adapter.submitList(out) {
                    if (!quiet) rows.post { rows.findViewHolderForAdapterPosition(0)?.itemView?.let { focusFirstCard(it) } }
                }
                status.text = if (out.isEmpty()) "Nothing here yet. Pick a library on the left." else ""
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexHome", "Home load failed", t)
                if (!quiet) status.text = "Couldn't load Home: ${t.message ?: "error"}"
            }
        }
    }

    private fun focusFirstCard(rowView: View) {
        val list = rowView.findViewById<RecyclerView>(R.id.hubItems) ?: return
        // Only take focus when nothing on screen has it yet (e.g. first open), not after a refresh.
        if (activity?.currentFocus != null && activity?.currentFocus?.isShown == true) return
        list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
    }

    private companion object {
        const val CONTINUE_ID = "continueWatching"
        val BROWSABLE = setOf("movie", "show", "season", "episode")
    }
}
