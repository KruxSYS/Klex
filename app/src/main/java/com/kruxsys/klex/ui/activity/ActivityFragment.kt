package com.kruxsys.klex.ui.activity

import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexClientId
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.ListLayoutManager
import com.kruxsys.klex.ui.common.OfflineText
import com.kruxsys.klex.tautulli.TautulliException
import com.kruxsys.klex.tautulli.TautulliPlay
import com.kruxsys.klex.tautulli.TautulliReply
import com.kruxsys.klex.tautulli.TautulliSession
import com.kruxsys.klex.tautulli.TautulliClient
import com.kruxsys.klex.tautulli.TautulliNotLinkedException
import com.kruxsys.klex.tautulli.TautulliStat
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.StatusView
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.formatClock
import com.kruxsys.klex.ui.home.HubRow
import com.kruxsys.klex.ui.home.HubRowAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.Locale

/**
 * Who's watching on the server (the user's linked Tautulli, directly or through server/tautulli-status.php):
 * what's playing now, with stream totals, what was watched recently and the most watched titles. OK on someone's stream plays the same item from where
 * they are ("jump to them"); a recent play opens its details.
 */
class ActivityFragment : Fragment(), PlaybackAwareScreen {

    private lateinit var rows: RecyclerView
    private lateinit var status: StatusView
    private lateinit var adapter: HubRowAdapter
    private var pollJob: Job? = null

    private var reply: TautulliReply? = null
    private var history: List<TautulliPlay> = emptyList()
    private var stats: List<TautulliStat> = emptyList()
    private var historyLoadedAt = 0L

    /** The cards shown, back to what they stand for. */
    private var sessionByItem: Map<PlexItem, TautulliSession> = emptyMap()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_rows, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        rows = view.findViewById(R.id.rows)
        status = view.findViewById(R.id.status)
        adapter = HubRowAdapter(
            server = ::imageServer,
            onItemClick = ::onItemClick,
            scale = { CardSizes.scale(browseHost.prefs.cardSize) }
        )
        rows.layoutManager = ListLayoutManager(requireContext())
        rows.adapter = adapter
        rows.itemAnimator = null
        status.text = "Loading…"
    }

    override fun onResume() {
        super.onResume()
        startPolling()
    }

    override fun onPause() {
        pollJob?.cancel()
        super.onPause()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) pollJob?.cancel() else {
            // Back from the link screen: start over against the (new) Tautulli.
            if (browseHost.tautulli.linkedAs != loadedFor) {
                reply = null
                history = emptyList()
                stats = emptyList()
                historyLoadedAt = 0L
                status.text = "Loading…"
            }
            startPolling()
        }
    }

    /** Which link the lists came from. */
    private var loadedFor: String? = null

    /** No Tautulli linked: say so, with a focused Link button (D15). */
    private fun showUnlinked() {
        adapter.submitList(emptyList())
        status.showAction("Link Tautulli to see what's playing", getString(R.string.link_action)) {
            browseHost.openLink(LinkService.TAUTULLI)
        }
    }

    /** After watching something, the lists are likely to have changed. */
    override fun onPlaybackStopped(lastRatingKey: String?) {
        historyLoadedAt = 0L
        startPolling()
    }

    /** What's playing every few seconds; recent plays now and then (the script caches them for 5 min). */
    private fun startPolling() {
        pollJob?.cancel()
        if (isHidden || view == null) return
        // ✅ Not while the app is in the background: leaving a room in onStop reports a playback
        // stop, and that restarted this 5 s poll until the app came back.
        if (!viewLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        loadedFor = browseHost.tautulli.linkedAs
        if (browseHost.isOffline) {
            adapter.submitList(emptyList())
            status.showAction(OfflineText.MESSAGE, OfflineText.OPEN) { browseHost.openDownloads() }
            return
        }
        if (!browseHost.tautulli.isLinked) {
            showUnlinked()
            return
        }
        pollJob = viewLifecycleOwner.lifecycleScope.launch {
            var first = reply == null
            while (isActive) {
                val withHistory = System.currentTimeMillis() - historyLoadedAt > HISTORY_REFRESH_MS
                load(withHistory, first)
                first = false
                delay(POLL_MS)
            }
        }
    }

    /** Retry after an error: poll again from scratch (the first good reply takes focus). */
    private fun retry() {
        status.text = "Loading…"
        reply = null
        startPolling()
    }

    private suspend fun load(withHistory: Boolean, first: Boolean) {
        val token = browseHost.prefs.activeToken
        try {
            val r = withContext(Dispatchers.IO) {
                browseHost.tautulli.fetch(token, withHistory = withHistory, withStats = withHistory)
            }
            reply = r
            repliedAt = System.currentTimeMillis()
            if (r.history != null) {
                history = r.history
                historyLoadedAt = System.currentTimeMillis()
            }
            r.stats?.let { stats = it }
            lost = null
            render(first)
        } catch (c: CancellationException) {
            throw c
        } catch (_: TautulliNotLinkedException) {
            pollJob?.cancel()
            showUnlinked()
        } catch (e: TautulliException) {
            val proxy = browseHost.prefs.tautulliMode == TautulliClient.MODE_PROXY
            if (e.code == 401 && !proxy) {
                // Trying again can't help; a new key can.
                reply = null
                status.showAction(e.message.orEmpty(), getString(R.string.link_change_tautulli)) { browseHost.openLink(LinkService.TAUTULLI) }
                adapter.submitList(emptyList())
                return
            }
            val text = when {
                e.code == 401 || e.code == 403 -> "Activity is only for people who use this server.\n${e.message}"
                else -> "Couldn't load activity: ${e.message}"
            }
            if (e.code != 401 && e.code != 403 && keepLastList()) return
            reply = null
            status.showError(text, retryAction = ::retry)
            adapter.submitList(emptyList())
        } catch (t: Throwable) {
            Log.w("PlexActivity", "Activity failed: ${t.javaClass.simpleName}")
            if (!keepLastList()) status.showError("Couldn't reach Tautulli (${ErrorText.describe(t)})", retryAction = ::retry)
        }
    }

    /** When the last good reply came, while newer polls fail. */
    private var lost: String? = null
    private var repliedAt = 0L

    /**
     * ✅ One failed poll used to empty the page and take the focus with it. The last list stays, and says how old it
     * is; false when there is none yet.
     */
    private fun keepLastList(): Boolean {
        if (reply == null) return false
        if (lost == null) {
            lost = "No answer from Tautulli since ${DateFormat.getTimeFormat(requireContext()).format(Date(repliedAt))}"
            render(first = false)
        }
        return true
    }

    private fun render(first: Boolean) {
        val r = reply ?: return
        val activity = r.activity
        val myClientId = PlexClientId.get(requireContext())
        val out = ArrayList<HubRow>()
        val byItem = HashMap<PlexItem, TautulliSession>()

        val sessions = activity?.sessions.orEmpty().filter { it.ratingKey != null && !it.live }
        if (sessions.isNotEmpty()) {
            val items = sessions.map { s ->
                val who = when {
                    s.machineId != null && s.machineId == myClientId -> "${s.user} (${if (DeviceProfile.isTouch(requireContext())) "this device" else "this TV"})"
                    r.callerId != null && s.userId == r.callerId -> "${s.user} (you)"
                    else -> s.user
                }
                val state = when (s.state) {
                    "paused" -> "Paused"
                    "buffering" -> "Loading"
                    else -> null
                }
                val item = PlexItem(
                    ratingKey = s.ratingKey!!,
                    title = s.title ?: "Untitled",
                    type = s.mediaType ?: "movie",
                    year = s.year,
                    thumb = s.thumb,
                    art = s.art,
                    durationMs = s.durationMs,
                    viewOffsetMs = s.positionNowMs(),
                    grandparentTitle = s.grandparentTitle,
                    parentIndex = s.season,
                    index = s.episode,
                    parentRatingKey = s.parentRatingKey,
                    grandparentRatingKey = s.grandparentRatingKey,
                    caption = listOfNotNull(
                        state,
                        who,
                        s.player ?: s.platform,
                        streamLabel(s)
                    ).joinToString(" · ")
                )
                byItem[item] = s
                item
            }
            out.add(HubRow(NOW_ID, nowPlayingTitle(r), items, wide = true))
        }

        if (history.isNotEmpty()) {
            val items = history.filter { it.ratingKey != null }.map { h ->
                PlexItem(
                    ratingKey = h.ratingKey!!,
                    title = h.title ?: "Untitled",
                    type = h.mediaType ?: "movie",
                    year = h.year,
                    thumb = h.thumb,
                    grandparentTitle = h.grandparentTitle,
                    parentIndex = h.season,
                    index = h.episode,
                    grandparentRatingKey = h.grandparentRatingKey,
                    caption = listOfNotNull(h.user, h.startedSec?.let(::ago)).joinToString(" · ")
                )
            }
            val title = if (sessions.isEmpty()) "Recently watched · nobody is watching right now" else "Recently watched"
            out.add(HubRow(HISTORY_ID, title, items, wide = false))
        }

        if (stats.isNotEmpty()) {
            val items = stats.mapNotNull { st ->
                PlexItem(
                    ratingKey = st.ratingKey ?: return@mapNotNull null,
                    title = st.title,
                    type = st.mediaType ?: "movie",
                    year = st.year,
                    thumb = st.thumb,
                    caption = listOfNotNull(
                        st.plays?.let { "$it play${if (it == 1) "" else "s"}" },
                        st.users?.let { "$it viewer${if (it == 1) "" else "s"}" }
                    ).joinToString(" · ").ifBlank { null }
                )
            }.distinctBy { it.ratingKey }
            if (items.isNotEmpty()) out.add(HubRow(STATS_ID, "Most watched · last 30 days", items, wide = false))
        }

        sessionByItem = byItem
        lost?.let { note -> out.firstOrNull()?.let { out[0] = it.copy(title = "${it.title} · $note") } }
        adapter.submitList(out) {
            if (first) rows.post { focusFirstCard() }
        }
        status.text = if (out.isEmpty()) lost ?: "Nobody is watching right now" else ""
    }

    private fun nowPlayingTitle(r: TautulliReply): String {
        val a = r.activity ?: return "Now playing"
        val parts = mutableListOf("Now playing")
        parts += "${a.streamCount} stream${if (a.streamCount == 1) "" else "s"}"
        val kinds = listOfNotNull(
            "${a.directPlay} direct play".takeIf { a.directPlay > 0 },
            "${a.directStream} direct stream".takeIf { a.directStream > 0 },
            "${a.transcode} transcoding".takeIf { a.transcode > 0 }
        )
        parts += kinds
        if (a.totalBandwidthKbps > 0) parts += String.format(Locale.US, "%.1f Mbps", a.totalBandwidthKbps / 1000.0)
        return parts.joinToString(" · ")
    }

    private fun streamLabel(s: TautulliSession): String? = listOfNotNull(
        when (s.transcodeDecision) {
            "direct play" -> "Direct play"
            "copy" -> "Direct stream"
            "transcode" -> "Transcode"
            else -> null
        },
        s.resolution
    ).joinToString(" ").ifBlank { null }

    private fun ago(startedSec: Long): String =
        DateUtils.getRelativeTimeSpanString(startedSec * 1000L, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

    private fun focusFirstCard() {
        if (activity?.currentFocus?.isShown == true) return
        val rowView = rows.findViewHolderForAdapterPosition(0)?.itemView ?: return
        val list = rowView.findViewById<RecyclerView>(R.id.hubItems) ?: return
        list.post { list.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
    }

    /** The server Tautulli reports on, from this account's list; artwork and playback go through it. */
    private fun tautulliServer(): PlexServer? {
        val id = reply?.serverId ?: return null
        return browseHost.servers.firstOrNull { it.clientIdentifier == id }
    }

    private fun imageServer(): PlexServer? = tautulliServer() ?: browseHost.server

    private fun onItemClick(row: HubRow, item: PlexItem) {
        if (row.id != NOW_ID) {
            openDetails(item)
            return
        }
        val s = sessionByItem[item] ?: return
        val mine = (s.machineId != null && s.machineId == PlexClientId.get(requireContext())) ||
                (reply?.callerId != null && s.userId == reply?.callerId)
        val name = listOfNotNull(
            s.grandparentTitle,
            listOfNotNull(s.season?.let { "S$it" }, s.episode?.let { "E$it" }).joinToString(" ").ifBlank { null },
            s.title
        ).joinToString(" · ")

        val actions = buildList<Pair<PanelOption, () -> Unit>> {
            if (!mine) {
                // Read when picked, so it's where they are then, not when the list opened.
                add(PanelOption("Watch from where ${s.user} is", "Now at ${formatClock(s.positionNowMs())}") to { play(s, fromTheirPosition = true) })
            }
            add(PanelOption("Play from the start") to { play(s, fromTheirPosition = false) })
            add(PanelOption("Details") to { openDetails(item) })
        }
        browseHost.showOptions(name, actions.map { it.first }) { i -> actions.getOrNull(i)?.second?.invoke() }
    }

    private fun play(s: TautulliSession, fromTheirPosition: Boolean) {
        val key = s.ratingKey ?: return
        if (!onTautulliServer()) return
        browseHost.play(key, if (fromTheirPosition) s.positionNowMs() else 0L, serverId = tautulliServer()?.clientIdentifier)
    }

    private fun openDetails(item: PlexItem) {
        if (!onTautulliServer()) return
        browseHost.openDetails(item.copy(serverId = tautulliServer()?.clientIdentifier))
    }

    /**
     * These ratingKeys belong to Tautulli's server, whichever is being browsed. ✅ With several sources they used to
     * open on the current one, where the same key is another title.
     */
    private fun onTautulliServer(): Boolean {
        if (tautulliServer() != null) return true
        browseHost.showMessage("${reply?.serverName ?: "The server Tautulli watches"} isn't one of your Plex servers")
        return false
    }

    private companion object {
        const val NOW_ID = "tautulliNow"
        const val HISTORY_ID = "tautulliHistory"
        const val STATS_ID = "tautulliStats"
        const val POLL_MS = 5_000L
        const val HISTORY_REFRESH_MS = 5 * 60_000L
    }
}
