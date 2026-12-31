package com.kruxsys.klex.ui.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.ListLayoutManager
import com.kruxsys.klex.ui.common.OfflineText
import com.kruxsys.klex.applyFocusScale
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.sync.HostRow
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.SyncAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.OptionsAdapter

/** Host a room, join one from the list, or leave. */
class SyncFragment : Fragment(), SyncAwareScreen {

    private lateinit var status: TextView
    private lateinit var btnHost: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var btnLeave: TextView
    private lateinit var roomsHeader: TextView
    private lateinit var rooms: RecyclerView
    private lateinit var roomsAdapter: OptionsAdapter
    private var shownRooms: List<HostRow?> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_sync, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        status = view.findViewById(R.id.syncStatus)
        btnHost = view.findViewById(R.id.btnHost)
        btnRefresh = view.findViewById(R.id.btnRefresh)
        btnLeave = view.findViewById(R.id.btnLeave)
        roomsHeader = view.findViewById(R.id.roomsHeader)
        rooms = view.findViewById(R.id.rooms)

        for (b in listOf(btnHost, btnRefresh, btnLeave)) {
            b.clickOnDpadCenter()
            b.applyFocusScale(1.04f)
        }
        btnHost.setOnClickListener { browseHost.startHosting() }
        btnRefresh.setOnClickListener { browseHost.refreshRooms() }
        btnLeave.setOnClickListener { browseHost.leaveRoom() }

        roomsAdapter = OptionsAdapter(emptyList()) { i -> shownRooms.getOrNull(i)?.let { browseHost.joinRoom(it.key) } }
        rooms.layoutManager = RoomsLayoutManager()
        rooms.adapter = roomsAdapter
        rooms.itemAnimator = null

        render()
        shownMode = browseHost.syncStatus.mode
        if (shownMode == "none") browseHost.refreshRooms()
    }

    private var shownMode = "none"

    override fun onSyncChanged() {
        if (view == null) return
        val mode = browseHost.syncStatus.mode
        val left = mode == "none" && shownMode != "none"
        shownMode = mode
        render()
        // ✅ Out of a room: the list is from before it, and still offered the room that had just closed.
        if (left) browseHost.refreshRooms()
    }

    private fun render() {
        val s = browseHost.syncStatus
        val inRoom = s.mode != "none"

        // No Plex server reachable: rooms need one (and downloads never play in rooms).
        if (browseHost.isOffline && !inRoom) {
            status.text = OfflineText.MESSAGE + ". Rooms need your media server."
            btnHost.text = OfflineText.OPEN
            btnHost.setOnClickListener { browseHost.openDownloads() }
            btnHost.visibility = View.VISIBLE
            btnRefresh.visibility = View.GONE
            btnLeave.visibility = View.GONE
            rooms.visibility = View.GONE
            roomsHeader.visibility = View.GONE
            if (view?.isShown == true && activity?.currentFocus?.isShown != true) btnHost.requestFocus()
            return
        }

        // No server set: one way forward, to Settings (F21).
        if (!browseHost.hasSyncServer && !inRoom) {
            status.text = getString(R.string.sync_server_missing)
            btnHost.text = getString(R.string.sync_open_settings)
            btnHost.setOnClickListener { browseHost.openSettings() }
            btnHost.visibility = View.VISIBLE
            btnRefresh.visibility = View.GONE
            btnLeave.visibility = View.GONE
            rooms.visibility = View.GONE
            roomsHeader.visibility = View.GONE
            if (view?.isShown == true && activity?.currentFocus?.isShown != true) btnHost.requestFocus()
            return
        }
        btnHost.text = getString(R.string.sync_start_hosting)
        btnHost.setOnClickListener { browseHost.startHosting() }
        btnRefresh.text = if (s.authError != null && !inRoom) "Try again" else "Refresh"
        val server = s.serverName

        status.text = when (s.mode) {
            "host" -> if (s.roomKey != null) {
                "Hosting room ${s.roomKey} · ${s.clientCount} viewer${if (s.clientCount == 1) "" else "s"}. Play anything and they follow."
            } else s.statusLine
            "client" -> s.channelName?.let { "Watching the live channel $it. It plays on its own; leave any time." }
                ?: "In room ${s.roomKey ?: ""}. The host picks what plays."
            // The sync server lists only rooms on Plex servers we can reach; this screen shows the current one.
            else -> s.authError
                ?: if (server != null) "Host a room so others with access to $server can watch with you, or join one below."
                else "Host a room so others can watch with you, or join one below."
        }

        btnHost.visibility = if (inRoom) View.GONE else View.VISIBLE
        btnRefresh.visibility = if (inRoom) View.GONE else View.VISIBLE
        btnLeave.visibility = if (inRoom) View.VISIBLE else View.GONE
        btnLeave.text = if (s.mode == "host") "Stop hosting" else if (s.channelName != null) "Leave channel" else "Leave room"

        rooms.visibility = if (inRoom) View.GONE else View.VISIBLE

        // People's rooms first (few, and the ones you were asked to join), then the server's live
        // channels under their group headings, in the server's order.
        val (channels, people) = s.rooms.partition { it.isChannel }
        val shown = mutableListOf<Pair<HostRow?, PanelOption>>()
        if (channels.isNotEmpty() && people.isNotEmpty()) shown += null to PanelOption(if (server != null) "Rooms on $server" else "Rooms", header = true)
        if (people.isEmpty()) {
            if (channels.isEmpty() && s.authError == null) {
                shown += null to PanelOption(
                    if (server != null) "No rooms on $server right now" else "No rooms right now",
                    "Start hosting on another device, then refresh"
                )
            }
        } else if (people.map { it.serverId }.distinct().size > 1) {
            // Several sources (2.7.0): each server's rooms under its name, in the order they came.
            people.groupBy { it.serverId }.forEach { (_, list) ->
                shown += null to PanelOption("Rooms on ${list.first().serverName ?: "a server"}", header = true)
                list.forEach { shown += it to roomOption(it) }
            }
        } else {
            people.forEach { shown += it to roomOption(it) }
        }
        channels.sortedBy { it.channelOrder }
            .groupBy { it.channelGroup ?: "Live channels" } // keeps the order of each group's first channel
            .forEach { (group, list) ->
                shown += null to PanelOption("$group · ${list.size}", header = true)
                list.forEach { shown += it to channelOption(it) }
            }
        roomsHeader.text = if (server != null) "Rooms on $server" else "Rooms"
        roomsHeader.visibility = if (inRoom || channels.isNotEmpty() || shown.isEmpty()) View.GONE else View.VISIBLE
        shownRooms = shown.map { it.first }
        roomsAdapter.submit(shown.map { it.second })

        // Keep the remote somewhere sensible when the buttons change under it.
        val focus = activity?.currentFocus
        if (focus != null && !focus.isShown && view?.isShown == true) {
            (if (inRoom) btnLeave else btnHost).requestFocus()
        }
    }

    /**
     * ✅ UP walks the list by adapter position, skipping headings, and leaves it for the buttons from
     * the first row. The default search stopped under a heading scrolled off the top (the channel
     * group titles): it only scrolled the heading into view and kept focus where it was, so after
     * scrolling down through the channels the Host / Refresh buttons were out of reach.
     */
    private inner class RoomsLayoutManager : ListLayoutManager(requireContext()) {
        override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
            if (direction != View.FOCUS_UP) return null
            val item = rooms.findContainingItemView(focused) ?: return null
            var p = getPosition(item) - 1
            while (p >= 0 && roomsAdapter.isHeader(p)) p--
            if (p < 0) {
                scrollToPosition(0) // the first heading shows again under the buttons
                return listOf(btnHost, btnLeave).firstOrNull { it.visibility == View.VISIBLE }
            }
            findViewByPosition(p)?.let { return it }
            // Not laid out yet: bring it in, then focus it; the key press is spent here.
            scrollToPosition(p)
            rooms.post { findViewByPosition(p)?.requestFocus() }
            return focused
        }
    }

    private fun roomOption(h: HostRow) = PanelOption(
        label = "${h.hostName} · ${h.key}",
        sub = listOfNotNull(
            // Every room here is on the current server (the heading says which).
            "${h.clientCount} watching",
            h.mediaTitle?.let { (if (h.playing) "Playing " else "Paused ") + it }
        ).joinToString(" · ")
    )

    /** A channel is known by its name; the room key means nothing to a viewer. */
    private fun channelOption(h: HostRow) = PanelOption(
        // The server's names start with a TV emoji; under a channel heading it's noise.
        label = h.hostName.removePrefix("📺").trim(),
        sub = listOfNotNull(
            h.mediaTitle?.let { (if (h.playing) "Now " else "Paused · ") + it },
            h.remainingMs?.takeIf { h.mediaTitle != null }?.let { "${formatLeft(it)} left" },
            "${h.clientCount} watching".takeIf { h.clientCount > 0 }
        ).joinToString(" · ")
    )

    private fun formatLeft(ms: Long): String {
        val min = (ms + 59_999) / 60_000
        return if (min >= 60) "${min / 60} h ${min % 60} min" else "$min min"
    }
}
