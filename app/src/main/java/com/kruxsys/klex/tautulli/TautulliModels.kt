package com.kruxsys.klex.tautulli

import android.os.SystemClock

/** One stream on the server right now (Tautulli get_activity, direct or through server/tautulli-status.php). */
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

/** One entry of a "most watched" list (get_home_stats top_movies / top_tv). */
data class TautulliStat(
    val listId: String,
    val title: String,
    /** The movie, or for a show list the show (Tautulli puts the show's key in rating_key there). */
    val ratingKey: String?,
    val mediaType: String?,
    val year: Int?,
    val thumb: String?,
    val plays: Int?,
    val users: Int?
)

data class TautulliReply(
    /** The Plex server Tautulli watches (matches PlexServer.clientIdentifier). */
    val serverId: String?,
    val serverName: String?,
    /** The viewer's Plex account id, as the script saw it (null when it doesn't check tokens). */
    val callerId: Long?,
    val activity: TautulliActivity?,
    val history: List<TautulliPlay>?,
    val stats: List<TautulliStat>? = null
)

/** Tautulli (or the proxy) refused or failed; [message] is its own explanation when it gave one. */
open class TautulliException(val code: Int, message: String) : Exception(message)

/** No Tautulli linked yet (Activity shows "Link Tautulli"). */
class TautulliNotLinkedException : TautulliException(0, "Link Tautulli to see what's playing.")

