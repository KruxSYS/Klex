package com.kruxsys.klex.tautulli

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * Tautulli replies to the app's models. Pure (org.json only), so it's tested on sanitised fixtures in
 * `app/src/test/resources/tautulli/`.
 *
 * Two shapes come in:
 * - **direct**: Tautulli's own `/api/v2` envelope `{"response":{"result","message","data"}}`, raw field
 *   names (`friendly_name`, `parent_media_index`, `view_offset`…), numbers often sent as strings;
 * - **proxy**: `server/tautulli-status.php`'s reply `{"ok", "server", "caller", "activity", "history", "stats"}`,
 *   already renamed (`user`, `season`, `view_offset_ms`…).
 */
object TautulliParser {

    /** The `data` of a direct `/api/v2` reply; throws [TautulliException] with Tautulli's message on an error. */
    fun unwrap(httpCode: Int, body: String): Any? {
        val root = try { JSONObject(body) } catch (_: JSONException) {
            throw TautulliException(httpCode, if (httpCode in 200..299) "That address answered, but not like Tautulli. Check the URL." else "Tautulli error (HTTP $httpCode)")
        }
        val response = root.optJSONObject("response")
            ?: throw TautulliException(httpCode, "That address answered, but not like Tautulli. Check the URL.")
        if (response.optString("result") != "success") {
            val message = response.str("message") ?: "Tautulli error (HTTP $httpCode)"
            // Tautulli answers a wrong key with HTTP 401 or 200 + "Invalid apikey".
            val code = if (message.contains("apikey", ignoreCase = true)) 401 else httpCode
            throw TautulliException(code, if (code == 401) "Tautulli refused that API key." else message)
        }
        return if (response.isNull("data")) null else response.opt("data")
    }

    // ------------------- direct /api/v2 -------------------

    /** get_server_info: the Plex server's machine identifier and name. */
    fun parseServerInfo(data: JSONObject?): Pair<String?, String?> =
        (data?.str("pms_identifier") ?: data?.str("machine_identifier")) to (data?.str("pms_name") ?: data?.str("name"))

    fun parseDirectActivity(data: JSONObject, received: Long): TautulliActivity {
        val sessions = data.optJSONArray("sessions").objects().map { s ->
            TautulliSession(
                sessionId = s.str("session_id") ?: s.str("session_key"),
                userId = s.long("user_id"),
                user = s.str("friendly_name") ?: s.str("user") ?: s.str("username") ?: "Someone",
                userThumb = s.str("user_thumb"),
                machineId = s.str("machine_id"),
                state = s.str("state"),
                mediaType = s.str("media_type"),
                ratingKey = s.str("rating_key"),
                parentRatingKey = s.str("parent_rating_key"),
                grandparentRatingKey = s.str("grandparent_rating_key"),
                title = s.str("title"),
                grandparentTitle = s.str("grandparent_title"),
                season = s.int("parent_media_index"),
                episode = s.int("media_index"),
                year = s.int("year"),
                thumb = s.str("thumb"),
                art = s.str("art"),
                live = s.bool("live"),
                viewOffsetMs = s.long("view_offset") ?: 0L,
                durationMs = s.long("duration") ?: s.long("stream_duration"),
                player = s.str("player"),
                platform = s.str("platform"),
                transcodeDecision = s.str("transcode_decision"),
                resolution = s.str("stream_video_full_resolution") ?: s.str("stream_video_resolution"),
                bandwidthKbps = s.int("bandwidth"),
                receivedAtElapsed = received
            )
        }
        return TautulliActivity(
            streamCount = data.int("stream_count") ?: sessions.size,
            directPlay = data.int("stream_count_direct_play") ?: 0,
            directStream = data.int("stream_count_direct_stream") ?: 0,
            transcode = data.int("stream_count_transcode") ?: 0,
            totalBandwidthKbps = data.int("total_bandwidth") ?: 0,
            sessions = sessions
        )
    }

    /** get_history: `data.data` rows, newest first. */
    fun parseDirectHistory(data: JSONObject?): List<TautulliPlay> = data?.optJSONArray("data").objects().map { r ->
        TautulliPlay(
            userId = r.long("user_id"),
            user = r.str("friendly_name") ?: r.str("user") ?: "Someone",
            mediaType = r.str("media_type"),
            ratingKey = r.str("rating_key"),
            grandparentRatingKey = r.str("grandparent_rating_key"),
            title = r.str("title"),
            grandparentTitle = r.str("grandparent_title"),
            season = r.int("parent_media_index"),
            episode = r.int("media_index"),
            year = r.int("year"),
            thumb = r.str("thumb"),
            startedSec = r.long("started") ?: r.long("date"),
            percentComplete = r.int("percent_complete"),
            watched = (r.double("watched_status") ?: 0.0) >= 1.0
        )
    }

    /**
     * get_home_stats (direct) or the proxy's `stats.lists`: only the title lists the app shows
     * ([TITLE_LISTS]), in that order. Rows without a rating key are dropped (they can't be opened).
     */
    fun parseHomeStats(lists: JSONArray?): List<TautulliStat> {
        val byId = lists.objects().associateBy { it.str("stat_id") ?: it.str("id") ?: "" }
        return TITLE_LISTS.flatMap { id ->
            byId[id]?.optJSONArray("rows").objects().mapNotNull { r ->
                val title = r.str("title") ?: return@mapNotNull null
                val key = r.str("rating_key") ?: r.str("grandparent_rating_key") ?: return@mapNotNull null
                TautulliStat(
                    listId = id,
                    title = title,
                    ratingKey = key,
                    mediaType = if (id.endsWith("_tv")) "show" else r.str("media_type") ?: "movie",
                    year = r.int("year"),
                    thumb = r.str("thumb") ?: r.str("grandparent_thumb"),
                    plays = r.int("total_plays"),
                    users = r.int("users_watched")
                )
            }.orEmpty()
        }
    }

    /** Most played movies and shows (Tautulli's ids). */
    val TITLE_LISTS = listOf("top_movies", "top_tv")

    // ------------------- proxy -------------------

    /** server/tautulli-status.php's reply. Throws [TautulliException] when it says `ok: false`. */
    fun parseProxyReply(httpCode: Int, body: String, received: Long): TautulliReply {
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (httpCode !in 200..299 || json == null || !json.optBoolean("ok")) {
            throw TautulliException(httpCode, json?.str("error") ?: if (json == null && httpCode in 200..299) "That address answered, but not like the Tautulli proxy. Check the URL." else "HTTP $httpCode")
        }
        val server = json.optJSONObject("server")
        return TautulliReply(
            serverId = server?.str("machine_identifier"),
            serverName = server?.str("name"),
            callerId = json.optJSONObject("caller")?.long("id"),
            activity = json.optJSONObject("activity")?.let { parseProxyActivity(it, received) },
            history = json.optJSONArray("history")?.let(::parseProxyHistory),
            stats = json.optJSONObject("stats")?.optJSONArray("lists")?.let(::parseHomeStats)
        )
    }

    private fun parseProxyActivity(a: JSONObject, received: Long): TautulliActivity {
        val sessions = a.optJSONArray("sessions").objects().map { s ->
            TautulliSession(
                sessionId = s.str("session_id"),
                userId = s.long("user_id"),
                user = s.str("user") ?: s.str("username") ?: "Someone",
                userThumb = s.str("user_thumb"),
                machineId = s.str("machine_id"),
                state = s.str("state"),
                mediaType = s.str("media_type"),
                ratingKey = s.str("rating_key"),
                parentRatingKey = s.str("parent_rating_key"),
                grandparentRatingKey = s.str("grandparent_rating_key"),
                title = s.str("title"),
                grandparentTitle = s.str("grandparent_title"),
                season = s.int("season"),
                episode = s.int("episode"),
                year = s.int("year"),
                thumb = s.str("thumb"),
                art = s.str("art"),
                live = s.bool("live"),
                viewOffsetMs = s.long("view_offset_ms") ?: 0L,
                durationMs = s.long("duration_ms"),
                player = s.str("player"),
                platform = s.str("platform"),
                transcodeDecision = s.str("transcode_decision"),
                resolution = s.str("stream_video_resolution"),
                bandwidthKbps = s.int("bandwidth_kbps"),
                receivedAtElapsed = received
            )
        }
        return TautulliActivity(
            streamCount = a.int("stream_count") ?: sessions.size,
            directPlay = a.int("direct_play") ?: 0,
            directStream = a.int("direct_stream") ?: 0,
            transcode = a.int("transcode") ?: 0,
            totalBandwidthKbps = a.int("total_bandwidth_kbps") ?: 0,
            sessions = sessions
        )
    }

    private fun parseProxyHistory(rows: JSONArray): List<TautulliPlay> = rows.objects().map { r ->
        TautulliPlay(
            userId = r.long("user_id"),
            user = r.str("user") ?: "Someone",
            mediaType = r.str("media_type"),
            ratingKey = r.str("rating_key"),
            grandparentRatingKey = r.str("grandparent_rating_key"),
            title = r.str("title"),
            grandparentTitle = r.str("grandparent_title"),
            season = r.int("season"),
            episode = r.int("episode"),
            year = r.int("year"),
            thumb = r.str("thumb"),
            startedSec = r.long("started"),
            percentComplete = r.int("percent_complete"),
            watched = r.bool("watched")
        )
    }

    // ------------------- lenient JSON (Tautulli sends many numbers as strings) -------------------

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(name: String): String? =
        if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    private fun JSONObject.double(name: String): Double? = when (val v = if (has(name) && !isNull(name)) opt(name) else null) {
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun JSONObject.long(name: String): Long? = double(name)?.toLong()

    private fun JSONObject.int(name: String): Int? = double(name)?.toInt()

    /** true / 1 / "1" / "true". */
    private fun JSONObject.bool(name: String): Boolean = when (val v = if (has(name) && !isNull(name)) opt(name) else null) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        is String -> v == "1" || v.equals("true", ignoreCase = true)
        else -> false
    }
}
