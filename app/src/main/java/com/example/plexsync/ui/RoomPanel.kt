package com.example.plexsync.ui

import android.content.Context
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.BackAwareEditText
import com.example.plexsync.R
import com.example.plexsync.sync.PeerRow
import com.example.plexsync.ui.common.OptionsAdapter
import kotlin.math.abs

/** Snapshot of a room for [RoomPanel]. */
data class RoomSnapshot(
    val mode: String,                  // "none" / "host" / "client"
    val roomKey: String?,
    val statusLine: String,
    val peers: List<PeerRow>,
    val selfId: String?,
    val referencePosMs: Long?,         // the host's position, to show each viewer's drift against
    val chat: List<String>,
    val channelName: String? = null
)

/** The watch-together panel over the player: who's here (and how far off), messages, reactions, leave. */
class RoomPanel(
    private val panel: View,
    private val actions: Actions
) {
    interface Actions {
        fun startHosting()
        fun sendMessage(text: String)
        fun leave()
        fun onPanelInputClosed()
    }

    private enum class Row(val label: String, val message: String? = null) {
        START_HOSTING("Start hosting this"),
        SEND("Send a message…"),
        NICE("👍  Nice", "👍"),
        HAHA("😂  Haha", "😂"),
        WOW("😮  Wow", "😮"),
        LOVE("❤️  Love it", "❤️"),
        SAD("😢  Sad", "😢"),
        SLEEPY("😴  I'm getting sleepy", "i am feeling sleepy"),
        PAUSE("✋  Pause please?", "can we pause for a moment?"),
        BRB("🚶  Be right back", "be right back"),
        LEAVE("Leave room"),
        STOP_HOSTING("Stop hosting")
    }

    private val context: Context = panel.context
    private val title: TextView = panel.findViewById(R.id.roomTitle)
    private val status: TextView = panel.findViewById(R.id.roomStatus)
    private val peersHeader: View = panel.findViewById(R.id.roomPeersHeader)
    private val peers: TextView = panel.findViewById(R.id.roomPeers)
    private val chatHeader: View = panel.findViewById(R.id.roomChatHeader)
    private val chat: TextView = panel.findViewById(R.id.roomChat)
    private val input: BackAwareEditText = panel.findViewById(R.id.roomInput)
    private val list: RecyclerView = panel.findViewById(R.id.roomActions)
    private var rows: List<Row> = emptyList()

    private val adapter = OptionsAdapter(emptyList()) { i -> rows.getOrNull(i)?.let(::onRow) }

    val isVisible: Boolean get() = panel.visibility == View.VISIBLE
    val isTyping: Boolean get() = input.visibility == View.VISIBLE

    init {
        list.layoutManager = LinearLayoutManager(context)
        list.adapter = adapter
        list.itemAnimator = null

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId != EditorInfo.IME_ACTION_SEND) return@setOnEditorActionListener false
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) actions.sendMessage(text)
            closeInput()
            true
        }
        input.onImeBack = { closeInput() }
    }

    fun show(snapshot: RoomSnapshot) {
        render(snapshot)
        panel.visibility = View.VISIBLE
        panel.bringToFront()
        focusFirstRow()
    }

    /** Focus the first action once it's laid out (right after new rows it doesn't exist yet). */
    private fun focusFirstRow(attempt: Int = 0) {
        list.post {
            if (!isVisible || isTyping) return@post
            val first = list.findViewHolderForAdapterPosition(0)?.itemView
            if (first != null && first.requestFocus()) return@post
            if (attempt < 10) focusFirstRow(attempt + 1)
        }
    }

    fun hide() {
        closeInput(refocus = false)
        panel.visibility = View.GONE
    }

    /** Close the message field if it's open; returns whether it was. */
    fun closeInputIfOpen(): Boolean {
        if (!isTyping) return false
        closeInput()
        return true
    }

    fun render(s: RoomSnapshot) {
        val inRoom = s.mode != "none"
        title.text = when (s.mode) {
            "host" -> "Hosting ${s.roomKey ?: ""}".trim()
            "client" -> s.channelName?.let { "Live · $it" } ?: "Room ${s.roomKey ?: ""}".trim()
            else -> "Watch together"
        }
        status.text = if (inRoom) s.statusLine else "Host a room and others can join from their TV or the web player."

        peersHeader.visibility = if (inRoom) View.VISIBLE else View.GONE
        peers.visibility = if (inRoom) View.VISIBLE else View.GONE
        peers.text = if (s.peers.isEmpty()) "Nobody else yet" else s.peers.joinToString("\n") { peerLine(it, s) }

        chatHeader.visibility = if (inRoom) View.VISIBLE else View.GONE
        chat.visibility = if (inRoom) View.VISIBLE else View.GONE
        chat.text = if (s.chat.isEmpty()) "No messages yet" else s.chat.takeLast(7).joinToString("\n")

        val newRows = when (s.mode) {
            "host" -> listOf(Row.SEND, Row.NICE, Row.HAHA, Row.WOW, Row.LOVE, Row.SAD, Row.SLEEPY, Row.BRB, Row.STOP_HOSTING)
            "client" -> listOf(Row.SEND, Row.NICE, Row.HAHA, Row.WOW, Row.LOVE, Row.SAD, Row.SLEEPY, Row.PAUSE, Row.BRB, Row.LEAVE)
            else -> listOf(Row.START_HOSTING)
        }
        if (newRows != rows) {
            // ✅ New rows replace the focused one (Start hosting -> the host's actions). Nothing took focus back
            // and everything behind the panel is blocked, so the remote did nothing until BACK and reopening.
            val panelHadFocus = isVisible && !isTyping && (list.hasFocus() || panel.findFocus() == null)
            rows = newRows
            adapter.submit(rows.map { PanelOption(it.label) })
            if (panelHadFocus) focusFirstRow()
        }
    }

    private fun peerLine(p: PeerRow, s: RoomSnapshot): String {
        val icon = when {
            p.playbackState == "buffering" -> "⏳"
            p.playing -> "▶"
            else -> "❚❚"
        }
        val who = buildString {
            append(p.name)
            if (p.role == "host") append(" (host)")
            if (p.id == s.selfId) append(" · you")
        }
        val ref = s.referencePosMs
        val drift = if (p.role != "host" && ref != null) p.posMs - ref else null
        val driftText = drift?.takeIf { abs(it) >= 500 }?.let { "  %+.1fs".format(it / 1000.0) } ?: ""
        return "$icon  $who$driftText"
    }

    private fun onRow(row: Row) {
        when (row) {
            Row.START_HOSTING -> actions.startHosting()
            Row.SEND -> openInput()
            Row.LEAVE, Row.STOP_HOSTING -> actions.leave()
            else -> row.message?.let(::sendReaction)
        }
    }

    private var lastReactionAt = 0L

    /** At most one reaction every 2 s, so a held OK doesn't flood the room. */
    private fun sendReaction(text: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastReactionAt < 2000L) return
        lastReactionAt = now
        actions.sendMessage(text)
    }

    private fun openInput() {
        input.visibility = View.VISIBLE
        input.setText("")
        input.requestFocus()
        input.post {
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeInput(refocus: Boolean = true) {
        if (!isTyping) return
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(input.windowToken, 0)
        input.visibility = View.GONE
        if (refocus) {
            focusFirstRow()
            actions.onPanelInputClosed()
        }
    }
}
