package com.example.plexsync.sync

import org.json.JSONObject

/** Room membership and the latest room state, shared by the host and client controllers. */
class SyncSession {
    var mode: SyncMode = SyncMode.NONE
    var roomKey: String? = null

    /** CLIENT: the live channel's name when the room joined is a server-run channel, else null. */
    var channelName: String? = null

    /** ✅ HOST: how many clients are in the room. */
    var clientCount = 0

    /** Our peer id, used to ignore our own echoed controls. */
    var selfId: String? = null

    /** Last stateV seen; sent back as a control's baseV. */
    var lastStateV = -1

    /** CLIENT: the most recent host state. */
    var lastHostState: JSONObject? = null

    /** Latest `clients` snapshot, by peer id. */
    val peers = LinkedHashMap<String, PeerRow>()

    /** Recent room messages ("Name: text"), oldest first, for the room panel. */
    val chat = ArrayDeque<String>()

    fun addChat(line: String) {
        chat.addLast(line)
        while (chat.size > CHAT_MAX) chat.removeFirst()
    }

    fun setPeers(rows: List<PeerRow>) {
        peers.clear()
        for (row in rows) peers[row.id] = row
    }

    /** Leave the room. The peer id and roster are kept; the roster clears when playback stops. */
    fun reset() {
        mode = SyncMode.NONE
        roomKey = null
        channelName = null
        clientCount = 0
        lastStateV = -1
        lastHostState = null
        chat.clear()
    }

    private companion object {
        const val CHAT_MAX = 50
    }
}
