package com.example.plexsync.sync

import android.os.Build
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import org.json.JSONArray
import org.json.JSONObject

/** org.json's optString turns JSON null into the string "null"; treat null, missing and blank as absent. */
fun JSONObject.str(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

enum class SyncMode { NONE, HOST, CLIENT }

/** A room from the `hosts` list. */
data class HostRow(
    val key: String,
    val hostName: String,
    val clientCount: Int,
    val serverName: String?,
    val mediaTitle: String?,
    val mediaType: String?,
    val playing: Boolean,
    /** A server-run live channel (AutoHost) rather than someone's room. */
    val isChannel: Boolean = false,
    /** Time left in what's playing when the list was sent, if the server knows the length. */
    val remainingMs: Long? = null,
    /** A channel's group heading ("Movies", "Anime", …) and its place in the server's order. */
    val channelGroup: String? = null,
    val channelOrder: Int = Int.MAX_VALUE
)

/** A peer from the `clients` snapshot. */
data class PeerRow(
    val id: String,
    val name: String,
    val role: String,         // "host" or "client"
    val posMs: Long,
    val bufferedMs: Long,
    val playbackState: String,
    val playing: Boolean
)

/**
 * Message shapes for the PlexSync WebSocket server.
 *
 * The wire contract is owned by PlexSyncElements/plex_sync_websocket (src/ws/protocol.js and the
 * README's "Wire contract"), and the web player (webui/js/ws.js, sync.js) must be able to read
 * everything sent from here. Check both before changing a shape.
 */
object SyncProtocol {
    const val TAG = "PlexSyncWS"
    const val URL = "wss://sync.example.com"

    /** The server closes these rooms itself, so a client ends its session rather than retrying. */
    val CLIENT_ROOM_END_CODES = setOf("ROOM_CLOSED", "HOST_DISCONNECTED", "ROOM_GONE", "NO_ROOM", "ROOM_FULL", "NOT_JOINED")

    /** The server refused the session outright. */
    val SESSION_REFUSED_CODES = setOf("TOO_MANY_ROOMS", "TOO_MANY_CONNECTIONS")

    /** Close codes the server uses when it ends a room or refuses a connection: retrying can't help. */
    fun isTerminalCloseCode(code: Int): Boolean = code in 4001..4003

    /** The name others see in a room when Settings has none: the device model. */
    val defaultName: String get() = Build.MODEL ?: "AndroidTV"

    // ------------------- outgoing -------------------

    fun helloHost(name: String): JSONObject = JSONObject()
        .put("t", "hello")
        .put("role", "host")
        .put("name", name)

    fun helloClient(key: String, name: String): JSONObject = JSONObject()
        .put("t", "hello")
        .put("role", "client")
        .put("key", key)
        .put("name", name)

    fun listHosts(): JSONObject = JSONObject().put("t", "listHosts")

    fun ping(nowMs: Long): JSONObject = JSONObject().put("t", "ping").put("ts", nowMs)

    fun notify(text: String): JSONObject = JSONObject()
        .put("t", "notify")
        .put("level", "info")
        .put("ttlMs", 6000) // must be a number: the server clamps a string to its 1500ms minimum
        .put("text", text)

    /** [baseV] is the last stateV seen; the server rejects a control issued against a stale view. */
    fun control(action: String, posMs: Long? = null, baseV: Int = -1): JSONObject = JSONObject().apply {
        put("t", "control")
        put("action", action)
        if (posMs != null) put("posMs", posMs)
        if (baseV >= 0) put("baseV", baseV)
    }

    /** [playbackState] uses the web viewer's vocabulary: playing / paused / buffering / ended. */
    fun clientState(posMs: Long, bufferedMs: Long, playing: Boolean, playbackState: String): JSONObject = JSONObject()
        .put("t", "clientState")
        .put("posMs", posMs)
        .put("bufferedMs", bufferedMs)
        .put("playing", playing)
        .put("playbackState", playbackState)

    /**
     * ✅ Same shape as the web host (webui/js/ws.js buildHostMediaPayload). A bare numeric id lets web
     * viewers resolve the item directly; "plex:<rk>" sent them into a title search.
     */
    fun hostMedia(ratingKey: String?, type: String?, title: String?, meta: PlexPlaybackMeta?): Any {
        if (ratingKey.isNullOrBlank()) return JSONObject.NULL
        val m = meta?.takeIf { it.ratingKey == ratingKey }
        return JSONObject().apply {
            put("id", ratingKey)
            put("ratingKey", ratingKey)
            put("key", ratingKey)
            put("type", type ?: m?.type ?: JSONObject.NULL)
            put("title", title ?: JSONObject.NULL)
            put("grandparentTitle", m?.grandparentTitle ?: JSONObject.NULL)
            put("parentTitle", m?.parentTitle ?: JSONObject.NULL)
            put("parentIndex", m?.parentIndex ?: JSONObject.NULL)
            put("index", m?.index ?: JSONObject.NULL)
            put("year", m?.year ?: JSONObject.NULL)
            put("guid", m?.guid ?: JSONObject.NULL)
            put("durationMs", m?.durationMs ?: JSONObject.NULL)
            // Kept for older Android clients, which look here first.
            put("plex", JSONObject().put("ratingKey", ratingKey))
        }
    }

    fun hostState(server: PlexServer, media: Any, playing: Boolean, posMs: Long, durMs: Long): JSONObject =
        JSONObject().apply {
            put("t", "state")
            put("source", source(server))
            put("media", media)
            put("playing", playing)
            put("posMs", posMs)
            put("rate", 1.0)
            if (durMs > 0) put("durMs", durMs)
        }

    /**
     * ✅ "Nothing playing", as the web host sends on stop; otherwise the server keeps dead-reckoning
     * the old item for the room.
     */
    fun hostStopped(server: PlexServer?): JSONObject = JSONObject().apply {
        put("t", "state")
        put("source", source(server))
        put("media", JSONObject.NULL)
        put("playing", false)
        put("posMs", 0)
        put("rate", 1.0)
        put("durMs", JSONObject.NULL)
    }

    private fun source(server: PlexServer?): Any =
        if (server == null) {
            JSONObject.NULL
        } else {
            JSONObject().put("serverId", server.clientIdentifier).put("serverName", server.name)
        }

    // ------------------- incoming -------------------

    fun extractRatingKey(state: JSONObject): String? {
        // Shapes seen on the wire:
        // 1) media.plex.ratingKey  (older Android hosts)
        // 2) media.ratingKey       (web host, current Android host)
        // 3) state.ratingKey       (some senders)
        // 4) media.id as a bare number (web) or "plex:<ratingKey>" (older Android hosts)
        val media = state.optJSONObject("media")
        media?.optJSONObject("plex")?.str("ratingKey")?.let { return it }
        media?.str("ratingKey")?.let { return it }
        state.str("ratingKey")?.let { return it }

        val id = media?.str("id")?.removePrefix("plex:")?.trim() ?: return null
        return id.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    fun extractType(state: JSONObject): String? =
        state.optJSONObject("media")?.str("type") ?: state.str("type")

    fun parseHosts(msg: JSONObject): List<HostRow> {
        val arr = msg.optJSONArray("hosts") ?: JSONArray()
        val serverTime = msg.optLong("serverTime", 0L)
        val out = ArrayList<HostRow>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // key is null when the server hides room keys; such a room can't be joined.
            val key = o.str("key") ?: continue
            val source = o.optJSONObject("source")
            val media = o.optJSONObject("media")
            val playing = o.optBoolean("playing", false)
            val channel = o.optJSONObject("channel")
            // Only AutoHost sends media.duration (an app host sends durationMs in its state, not here).
            val duration = media?.optLong("duration", 0L)?.takeIf { it > 0 }
            val remaining = duration?.let {
                val sinceUpdate = if (playing && serverTime > 0) (serverTime - o.optLong("updatedAt", serverTime)).coerceAtLeast(0L) else 0L
                (it - o.optLong("posMs", 0L) - sinceUpdate).coerceAtLeast(0L)
            }
            out.add(
                HostRow(
                    key = key,
                    hostName = o.str("hostName") ?: "Host",
                    clientCount = o.optInt("clientCount", 0),
                    serverName = source?.str("serverName"),
                    mediaTitle = media?.str("title"),
                    mediaType = media?.str("type"),
                    playing = playing,
                    isChannel = o.optBoolean("isAutoHost", false),
                    remainingMs = remaining,
                    channelGroup = channel?.str("group"),
                    channelOrder = channel?.optInt("order", Int.MAX_VALUE) ?: Int.MAX_VALUE
                )
            )
        }
        return out
    }

    fun parsePeers(msg: JSONObject): List<PeerRow> {
        val arr = msg.optJSONArray("peers") ?: JSONArray()
        val out = ArrayList<PeerRow>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.str("id") ?: continue
            // str(), not optString(name, fallback): a JSON null name showed as "null".
            val role = o.str("role") ?: "client"
            out.add(
                PeerRow(
                    id = id,
                    name = o.str("name") ?: if (role == "host") "Host" else "Client",
                    role = role,
                    posMs = o.optLong("posMs", 0L).coerceAtLeast(0L),
                    bufferedMs = o.optLong("bufferedMs", 0L).coerceAtLeast(0L),
                    playbackState = o.str("playbackState") ?: "unknown",
                    playing = o.optBoolean("playing", false)
                )
            )
        }
        return out
    }
}
