package com.example.plexsync.tautulli

import android.os.SystemClock
import com.example.plexsync.PlexHttp
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/** One stream on the server right now (Tautulli get_activity, through server/tautulli-status.php). */
data class TautulliSession(
    val sessionId: String?,
    val userId: Long?,
    val user: String,
    val userThumb: String?,
    /** The Plex client ID of the device playing (this TV's own session matches PlexClientId). */
    val machineId: String?,
    val state: String?,                  // playing / paused / buffering
    val mediaType: String?,              // movie / episode / track / clip
    val ratingKey: String?,
    val parentRatingKey: String?,
    val grandparentRatingKey: String?,
    val title: String?,
    val grandparentTitle: String?,
    val season: Int?,
    val episode: Int?,
    val year: Int?,
    val thumb: String?,
    val art: String?,
    val live: Boolean,
    val viewOffsetMs: Long,
    val durationMs: Long?,
    val player: String?,
    val platform: String?,
    val transcodeDecision: String?,      // direct play / copy / transcode
    val resolution: String?,
    val bandwidthKbps: Int?,
    /** SystemClock.elapsedRealtime() when the reply arrived, to move a playing position on. */
    val receivedAtElapsed: Long
) {
    val isPlaying: Boolean get() = state == "playing"

    /** Where they are now: the reported position, plus the time since if they're playing. */
    fun positionNowMs(): Long {
        val moved = if (isPlaying) SystemClock.elapsedRealtime() - receivedAtElapsed else 0L
        val pos = viewOffsetMs + moved
        return durationMs?.let { pos.coerceAtMost(it) } ?: pos
    }
}

/** A recent play (Tautulli get_history). */
data class TautulliPlay(
    val userId: Long?,
    val user: String,
    val mediaType: String?,
    val ratingKey: String?,
    val grandparentRatingKey: String?,
    val title: String?,
    val grandparentTitle: String?,
    val season: Int?,
    val episode: Int?,
    val year: Int?,
    val thumb: String?,
    val startedSec: Long?,
    val percentComplete: Int?,
    val watched: Boolean
)

data class TautulliActivity(
    val streamCount: Int,
    val directPlay: Int,
    val directStream: Int,
    val transcode: Int,
    val totalBandwidthKbps: Int,
    val sessions: List<TautulliSession>
)

data class TautulliReply(
    /** The Plex server Tautulli watches (matches PlexServer.clientIdentifier). */
    val serverId: String?,
    val serverName: String?,
    /** The viewer's Plex account id, as the script saw it (null when it doesn't check tokens). */
    val callerId: Long?,
    val activity: TautulliActivity?,
    val history: List<TautulliPlay>?
)

/** The script refused or failed; [message] is its own explanation when it gave one. */
class TautulliException(val code: Int, message: String) : Exception(message)

/**
 * Server activity from Tautulli, through our PHP script so the app never holds the Tautulli API key.
 * The viewer's Plex token proves they use the server. Blocking; call on IO.
 */
object TautulliStatus {
    /** ✅ Hardcoded like the sync server's address (server/tautulli-status.php, uploaded under a private name). */
    const val URL = "https://tautulli-proxy.example.com/tautulli-status.php"

    fun fetch(plexToken: String, sections: String): TautulliReply {
        val req = Request.Builder()
            .url("$URL?sections=$sections")
            .header("X-Plex-Token", plexToken)
            .header("Accept", "application/json")
            .build()
        val (code, body) = PlexHttp.client.newCall(req).execute().use { it.code to it.body.string() }
        val json = runCatching { JSONObject(body) }.getOrNull()
        if (code !in 200..299 || json == null || !json.optBoolean("ok")) {
            throw TautulliException(code, json?.optString("error")?.takeIf { it.isNotBlank() } ?: "HTTP $code")
        }
        val received = SystemClock.elapsedRealtime()
        val server = json.optJSONObject("server")
        return TautulliReply(
            serverId = server?.str("machine_identifier"),
            serverName = server?.str("name"),
            callerId = json.optJSONObject("caller")?.long("id"),
            activity = json.optJSONObject("activity")?.let { parseActivity(it, received) },
            history = json.optJSONArray("history")?.let(::parseHistory)
        )
    }

    private fun parseActivity(a: JSONObject, received: Long): TautulliActivity {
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
                live = s.optBoolean("live"),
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
            streamCount = a.optInt("stream_count", sessions.size),
            directPlay = a.optInt("direct_play"),
            directStream = a.optInt("direct_stream"),
            transcode = a.optInt("transcode"),
            totalBandwidthKbps = a.optInt("total_bandwidth_kbps"),
            sessions = sessions
        )
    }

    private fun parseHistory(rows: JSONArray): List<TautulliPlay> = rows.objects().map { r ->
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
            watched = r.optBoolean("watched")
        )
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(name: String): String? =
        if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

    private fun JSONObject.long(name: String): Long? = if (isNull(name) || !has(name)) null else optLong(name)

    private fun JSONObject.int(name: String): Int? = if (isNull(name) || !has(name)) null else optInt(name)
}
