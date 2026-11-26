package com.kruxsys.klex.tautulli

import android.os.SystemClock
import android.util.Log
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.PlexHttp
import com.kruxsys.klex.link.LinkHttp
import com.kruxsys.klex.link.SecretStore
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Server activity from the user's own Tautulli (Activity screen). Blocking; call on IO.
 *
 * Two modes, picked when linking (Settings › Connected services):
 * - [MODE_API_KEY] (default): calls Tautulli's `/api/v2` directly with its API key (`get_server_info`,
 *   `get_activity`, `get_history`, `get_home_stats`). The key is kept in [SecretStore] and never logged;
 *   request URLs are logged only through [LinkHttp.redactUrl].
 * - [MODE_PROXY]: `server/tautulli-status.php` on the user's web server, which holds the key itself; the
 *   app sends only the viewer's Plex token.
 */
class TautulliClient(private val prefs: AppPrefs, private val secrets: SecretStore) {

    companion object {
        private const val TAG = "PlexActivity"
        const val MODE_API_KEY = "apikey"
        const val MODE_PROXY = "proxy"
        private const val HISTORY_LENGTH = 25
        private const val STATS_DAYS = 30
        private const val STATS_COUNT = 10

        /** A typed Tautulli address as a base URL (scheme added, trailing `/` and `/api/v2` removed), or null. */
        fun normaliseUrl(raw: String?): String? = LinkHttp.normaliseBaseUrl(raw, listOf("/api/v2"))
    }

    /** The Plex server Tautulli watches; asked once per link (it doesn't change). */
    @Volatile private var serverInfo: Pair<String?, String?>? = null
    /** The viewer's Plex account id per token, for "(you)" in direct mode. */
    @Volatile private var caller: Pair<String, Long?>? = null

    val isLinked: Boolean get() = prefs.tautulliUrl != null
    val linkedAs: String? get() = prefs.tautulliUrl?.let { prefs.tautulliLinkedAs }
    private val mode: String get() = if (prefs.tautulliMode == MODE_PROXY) MODE_PROXY else MODE_API_KEY

    /**
     * What's playing (and, when asked, recent plays and the most watched lists). [plexToken] is the viewer's:
     * the proxy checks it; direct mode uses it to find which Tautulli user "you" are.
     */
    fun fetch(plexToken: String, withHistory: Boolean, withStats: Boolean): TautulliReply {
        val url = prefs.tautulliUrl ?: throw TautulliNotLinkedException()
        return if (mode == MODE_PROXY) {
            fetchProxy(url, plexToken, listOfNotNull("activity", "history".takeIf { withHistory }, "stats".takeIf { withStats }))
        } else {
            val key = secrets.get(SecretStore.TAUTULLI_API_KEY)
                ?: throw TautulliException(401, "The Tautulli API key is missing. Link Tautulli again in Settings › Connected services.")
            fetchDirect(url, key, plexToken, withHistory, withStats)
        }
    }

    private fun fetchDirect(url: String, key: String, plexToken: String, withHistory: Boolean, withStats: Boolean): TautulliReply {
        val info = serverInfo ?: TautulliParser.parseServerInfo(command(url, key, "get_server_info") as? JSONObject).also { serverInfo = it }
        val activity = command(url, key, "get_activity") as? JSONObject
        val received = SystemClock.elapsedRealtime()
        val history = if (withHistory) {
            TautulliParser.parseDirectHistory(
                command(url, key, "get_history", "length" to "$HISTORY_LENGTH", "order_column" to "date", "order_dir" to "desc") as? JSONObject
            )
        } else null
        val stats = if (withStats) {
            runCatching {
                TautulliParser.parseHomeStats(command(url, key, "get_home_stats", "time_range" to "$STATS_DAYS", "stats_count" to "$STATS_COUNT") as? JSONArray)
            }.onFailure { Log.w(TAG, "Tautulli home stats failed: ${it.message}") }.getOrNull()
        } else null
        return TautulliReply(
            serverId = info.first,
            serverName = info.second,
            callerId = callerId(plexToken),
            activity = activity?.let { TautulliParser.parseDirectActivity(it, received) },
            history = history,
            stats = stats
        )
    }

    private fun fetchProxy(url: String, plexToken: String, sections: List<String>): TautulliReply {
        val httpUrl = url.toHttpUrlOrNull()?.newBuilder()?.setQueryParameter("sections", sections.joinToString(","))?.build()
            ?: throw TautulliException(0, "The proxy address isn't a URL.")
        val req = Request.Builder().url(httpUrl).header("X-Plex-Token", plexToken).header("Accept", "application/json").build()
        val (code, body) = PlexHttp.client.newCall(req).execute().use { it.code to it.body.string() }
        return TautulliParser.parseProxyReply(code, body, SystemClock.elapsedRealtime())
    }

    /** One `/api/v2` command; its `data`. */
    private fun command(url: String, key: String, cmd: String, vararg params: Pair<String, String>): Any? {
        val httpUrl = "$url/api/v2".toHttpUrlOrNull()?.newBuilder()
            ?.addQueryParameter("apikey", key)
            ?.addQueryParameter("cmd", cmd)
            ?.apply { params.forEach { (k, v) -> addQueryParameter(k, v) } }
            ?.build() ?: throw TautulliException(0, "The Tautulli address isn't a URL.")
        val req = Request.Builder().url(httpUrl).header("Accept", "application/json").build()
        val (code, body) = PlexHttp.client.newCall(req).execute().use { it.code to it.body.string() }
        if (code == 401 || code == 403) throw TautulliException(401, "Tautulli refused that API key.")
        if (code !in 200..299 && code != 400) {
            Log.w(TAG, "Tautulli $cmd: HTTP $code (${LinkHttp.redactUrl(httpUrl.toString())})")
        }
        return TautulliParser.unwrap(code, body)
    }

    /**
     * The viewer's Plex account id (Tautulli's user_id), from plex.tv for the token in use; cached per token.
     * Only labels "(you)", so a failure just leaves it out.
     */
    private fun callerId(plexToken: String): Long? {
        val tag = Integer.toHexString(plexToken.hashCode())
        caller?.let { (t, id) -> if (t == tag) return id }
        val id = runCatching {
            val req = Request.Builder().url("https://plex.tv/api/v2/user")
                .header("X-Plex-Token", plexToken).header("Accept", "application/json").build()
            PlexHttp.client.newCall(req).execute().use { res ->
                if (!res.isSuccessful) null else JSONObject(res.body.string()).optLong("id").takeIf { it > 0 }
            }
        }.getOrNull()
        caller = tag to id
        return id
    }

    /**
     * Checks the link and saves it only when Tautulli (or the proxy) answers with its Plex server. Returns
     * "Tautulli (server) @ host". Throws [TautulliException] with a reason.
     */
    fun link(rawUrl: String?, mode: String, apiKey: String?, plexToken: String): String {
        val proxy = mode == MODE_PROXY
        val url = (if (proxy) LinkHttp.normaliseBaseUrl(rawUrl) else normaliseUrl(rawUrl))
            ?: throw TautulliException(0, if (proxy) "Enter the proxy script's address." else "Enter the Tautulli address, like https://tautulli.example.com")
        val name: String?
        if (proxy) {
            val r = fetchProxy(url, plexToken, listOf("activity"))
            if (r.serverId == null) throw TautulliException(0, "The proxy answered without a Plex server. Check its settings.")
            name = r.serverName
        } else {
            val key = apiKey?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw TautulliException(0, "Enter the API key from Tautulli › Settings › Web Interface.")
            val info = TautulliParser.parseServerInfo(command(url, key, "get_server_info") as? JSONObject)
            if (info.first == null) throw TautulliException(0, "Tautulli answered, but isn't connected to a Plex server yet.")
            name = info.second
            secrets.put(SecretStore.TAUTULLI_API_KEY, key)
        }
        if (proxy) secrets.remove(SecretStore.TAUTULLI_API_KEY)
        prefs.tautulliUrl = url
        prefs.tautulliMode = if (proxy) MODE_PROXY else MODE_API_KEY
        prefs.tautulliLinkedAs = LinkHttp.linkedAs(name?.let { "Tautulli ($it)" } ?: "Tautulli", url)
        serverInfo = null
        Log.i(TAG, "Linked Tautulli (${prefs.tautulliMode})")
        return prefs.tautulliLinkedAs.orEmpty()
    }

    fun unlink() {
        secrets.remove(SecretStore.TAUTULLI_API_KEY)
        prefs.tautulliUrl = null
        prefs.tautulliMode = null
        prefs.tautulliLinkedAs = null
        serverInfo = null
    }
}
