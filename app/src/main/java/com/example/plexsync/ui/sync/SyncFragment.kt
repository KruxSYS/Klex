package com.example.plexsync.ui.sync

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.R
import com.example.plexsync.applyFocusScale
import com.example.plexsync.clickOnDpadCenter
import com.example.plexsync.sync.HostRow
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.SyncAwareScreen
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.OptionsAdapter

/** Host a room, join one from the list, or leave. */
class SyncFragment : Fragment(), SyncAwareScreen {

    private lateinit var status: TextView
    private lateinit var btnHost: TextView
    private lateinit var btnRefresh: TextView
    private lateinit var btnLeave: TextView
    private lateinit var roomsHeader: TextView
    private lateinit var rooms: RecyclerView
    private lateinit var roomsAdapter: OptionsAdapter
    private var shownRooms: List<HostRow> = emptyList()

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
        rooms.layoutManager = LinearLayoutManager(requireContext())
        rooms.adapter = roomsAdapter
        rooms.itemAnimator = null

        render()
        if (browseHost.syncStatus.mode == "none") browseHost.refreshRooms()
    }

    override fun onSyncChanged() {
        if (view != null) render()
    }

    private fun render() {
        val s = browseHost.syncStatus
        val inRoom = s.mode != "none"

        status.text = when (s.mode) {
            "host" -> if (s.roomKey != null) {
                "Hosting room ${s.roomKey} · ${s.clientCount} viewer${if (s.clientCount == 1) "" else "s"}. Play anything and they follow."
            } else s.statusLine
            "client" -> "In room ${s.roomKey ?: ""}. The host picks what plays."
            else -> "Host a room so others can watch with you, or join one below."
        }

        btnHost.visibility = if (inRoom) View.GONE else View.VISIBLE
        btnRefresh.visibility = if (inRoom) View.GONE else View.VISIBLE
        btnLeave.visibility = if (inRoom) View.VISIBLE else View.GONE
        btnLeave.text = if (s.mode == "host") "Stop hosting" else "Leave room"

        roomsHeader.visibility = if (inRoom) View.GONE else View.VISIBLE
        rooms.visibility = if (inRoom) View.GONE else View.VISIBLE

        shownRooms = s.rooms
        roomsAdapter.submit(
            if (s.rooms.isEmpty()) {
                listOf(PanelOption("No rooms right now", "Start hosting on another device, then refresh"))
            } else {
                s.rooms.map { h ->
                    PanelOption(
                        label = "${h.hostName} · ${h.key}",
                        sub = listOfNotNull(
                            h.serverName,
                            "${h.clientCount} watching",
                            h.mediaTitle?.let { (if (h.playing) "Playing " else "Paused ") + it }
                        ).joinToString(" · ")
                    )
                }
            }
        )

        // Keep the remote somewhere sensible when the buttons change under it.
        val focus = activity?.currentFocus
        if (focus != null && !focus.isShown && view?.isShown == true) {
            (if (inRoom) btnLeave else btnHost).requestFocus()
        }
    }
}
