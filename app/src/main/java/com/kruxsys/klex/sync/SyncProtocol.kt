package com.kruxsys.klex.sync

import android.os.Build
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexServer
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
    val channelOrder: Int = Int.MAX_VALUE,
    /** The Plex server (machineIdentifier) the room or channel belongs to; null from an older server. */
    val serverId: String? = null
)

/** A Plex server the sync server verified our access to (the `auth` reply). */
data class AuthServer(
    val serverId: String,
    val serverName: String,
    val owned: Boolean,
    val canManage: Boolean
)

/** The `auth` reply: [ok] false when plex.tv refused the token (an `error` follows with the reason). */
data class AuthResult(val ok: Boolean, val servers: List<AuthServer>)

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
 * Message shapes for the Klex watch-party WebSocket server; its address is AppPrefs.syncServerUrl.
 *
 * The wire contract lives in this repository: service/sync/src/ws/protocol.js and the "Wire
 * contract" in service/sync/README.md. The web player (service/web/player/js/ws.js, sync.js) must
 * be able to read everything sent from here. Check both before changing a shape.
 *
 * Klex scopes rooms by Plex server: the first frame on every connection is [auth] with the Plex
 * token, a host's hello names its server ([helloHost]), and `hosts` lists only rooms on servers
 * the account can reach (each row with its `serverId`).
 */
object SyncProtocol {
    const val TAG = "PlexSyncWS"

    /** The server closes these rooms itself, so a client ends its session rather than retrying. */
    val CLIENT_ROOM_END_CODES = setOf("ROOM_CLOSED", "HOST_DISCONNECTED", "ROOM_GONE", "NO_ROOM", "ROOM_FULL", "NOT_JOINED", "NO_ACCESS")

    /** The server refused the session outright (hosting or joining can't go on). */
    val SESSION_REFUSED_CODES = setOf(
        "TOO_MANY_ROOMS", "TOO_MANY_CONNECTIONS", "AUTH_REQUIRED", "AUTH_FAILED", "NO_ACCESS", "SERVER_MISMATCH"
    )

    /** Codes about our Plex sign-in, shown on the Sync screen rather than as a toast while browsing. */
    val AUTH_CODES = setOf("AUTH_REQUIRED", "AUTH_FAILED", "AUTH_UNAVAILABLE")

    /** Close codes the server uses when it ends a room or refuses a connection: retrying can't help. */
    fun isTerminalCloseCode(code: Int): Boolean = code in 4001..4003

    /** The name others see in a room when Settings has none: the device model. */
    val defaultName: String get() = Build.MODEL ?: "AndroidTV"

    // ------------------- outgoing -------------------

    /** First frame on every connection: the sync server checks the token with plex.tv. */
    fun auth(token: String): JSONObject = JSONObject().put("t", "auth").put("token", token)

    /**
     * Jellyfin (2.5.0): the server's address and the access token; the sync server checks them with that
     * server and scopes our rooms to `jf:<ServerId>`. Plex keeps the plain [auth] (no `kind`).
     */
    fun authJellyfin(url: String, token: String): JSONObject =
        JSONObject().put("t", "auth").put("kind", "jellyfin").put("url", url).put("token", token)

    /**
     * Emby (2.7.0): the sync server checks the token with that Emby server. Emby can't say whose a token
     * is, so [deviceId] (this install's DeviceId) names the session to read the user from; [userId] is the
     * one this device signed in as.
     */
    fun authEmby(url: String, token: String, userId: String, deviceId: String): JSONObject =
        JSONObject().put("t", "auth").put("kind", "emby").put("url", url).put("token", token)
            .put("userId", userId).put("deviceId", deviceId)

    /** One signed-in source as the sync server checks it. */
    data class Cred(val kind: String, val token: String, val url: String? = null, val userId: String? = null, val deviceId: String? = null) {
        fun toJson(): JSONObject = JSONObject().put("kind", kind).put("token", token).apply {
            url?.let { put("url", it) }
            userId?.let { put("userId", it) }
            deviceId?.let { put("deviceId", it) }
        }
    }

    /** Most sign-ins one `auth` frame may carry (the sync server's limit). */
    const val MAX_CREDS = 6

    /**
     * The first frame of a connection for every signed-in source. ✅ One source: exactly the frame the app
     * sent before 2.7.0 (`auth` with the Plex token, or Jellyfin's), so a single-source user and older
     * sync servers see no change. Several: `{t:auth, creds:[…]}`, Plex first (its account names the
     * peer), at most [MAX_CREDS]. Null with none.
     */
    fun authFor(creds: List<Cred>): JSONObject? {
        val list = creds.sortedBy { if (it.kind == "plex") 0 else 1 }.take(MAX_CREDS)
        if (list.isEmpty()) return null
        if (list.size == 1) {
            val c = list[0]
            return when (c.kind) {
                "jellyfin" -> authJellyfin(c.url.orEmpty(), c.token)
                "emby" -> authEmby(c.url.orEmpty(), c.token, c.userId.orEmpty(), c.deviceId.orEmpty())
                else -> auth(c.token)
            }
        }
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        return JSONObject().put("t", "auth").put("creds", arr)
    }

    /** [serverId] is the Plex server being played from (machineIdentifier); the room is tied to it. */
    fun helloHost(name: String, serverId: String?): JSONObject = JSONObject()
        .put("t", "hello")
        .put("role", "host")
        .put("name", name)
        .apply { if (!serverId.isNullOrBlank()) put("serverId", serverId) }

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
    /**
     * [jellyfin]: the item is a Jellyfin one (`ratingKey` = its item id, 32 hex): tagged `backend`, and
     * without the legacy `plex {ratingKey}` that only older Android clients read.
     */
    fun hostMedia(ratingKey: String?, type: String?, title: String?, meta: PlexPlaybackMeta?, jellyfin: Boolean = false, emby: Boolean = false): Any {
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
            if (jellyfin || emby) {
                // Jellyfin / Emby (2.7.0): the item id, read by clients through their own server's api.
                put("backend", if (emby) "emby" else "jellyfin")
            } else {
                // Kept for older Android clients, which look here first.
                put("plex", JSONObject().put("ratingKey", ratingKey))
            }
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

    /**
     * ✅ The id comes from another device and goes into requests to our own server, with our token, so it
     * must be a plain id: "../sections/all/refresh?x=" would have called something else there. (The sync
     * server drops such ids too, but the address of that server is a setting.)
     */
    private val ITEM_ID = Regex("[A-Za-z0-9_-]{1,64}")

    fun extractRatingKey(state: JSONObject): String? = rawRatingKey(state)?.takeIf { ITEM_ID.matches(it) }

    private fun rawRatingKey(state: JSONObject): String? {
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
                    channelOrder = channel?.optInt("order", Int.MAX_VALUE) ?: Int.MAX_VALUE,
                    serverId = o.str("serverId") ?: source?.str("serverId")
                )
            )
        }
        return out
    }

    /**
     * The rooms and channels of one Plex server: what the Sync screen shows. With no current server
     * (still loading) nothing is shown; rows without a server id come from an older, unscoped sync
     * server and are kept only when no row has one.
     */
    fun hostsForServer(rows: List<HostRow>, serverId: String?): List<HostRow> {
        if (serverId.isNullOrBlank()) return emptyList()
        if (rows.none { it.serverId != null }) return rows
        return rows.filter { it.serverId == serverId }
    }

    /**
     * 2.7.0: the rooms on any of [serverIds] (every signed-in source's server), in that order, rooms of a
     * server before its channels as the server sent them. Live channels are Plex-only: one on a `jf:` /
     * `emby:` id is never listed. Rows without a serverId (an old sync server) are kept as they are.
     */
    fun hostsForServers(rows: List<HostRow>, serverIds: List<String>): List<HostRow> {
        val ids = serverIds.filter { it.isNotBlank() }.distinct()
        if (ids.isEmpty()) return emptyList()
        if (rows.none { it.serverId != null }) return rows
        return ids.flatMap { id ->
            rows.filter { it.serverId == id && !(it.isChannel && isMediaBrowserScope(id)) }
        }
    }

    /** A Jellyfin (`jf:`) or Emby (`emby:`) server id: no channels, Jellyfin-style wording. */
    fun isMediaBrowserScope(serverId: String?): Boolean =
        serverId?.startsWith("jf:") == true || serverId?.startsWith("emby:") == true

    fun parseAuth(msg: JSONObject): AuthResult {
        val arr = msg.optJSONArray("servers") ?: JSONArray()
        val servers = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.str("serverId") ?: return@mapNotNull null
            AuthServer(
                serverId = id,
                serverName = o.str("serverName") ?: "Plex server",
                owned = o.optBoolean("owned", false),
                canManage = o.optBoolean("canManage", false)
            )
        }
        return AuthResult(ok = msg.optBoolean("ok", false), servers = servers)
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
