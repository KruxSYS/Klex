package com.kruxsys.klex.seerr

/** Seerr's MediaStatus (server/constants/media.ts): where a title stands on the Plex server. */
object MediaStatus {
    const val UNKNOWN = 1
    const val PENDING = 2              // requested, waiting for approval
    const val PROCESSING = 3           // approved, on its way
    const val PARTIALLY_AVAILABLE = 4
    const val AVAILABLE = 5
    const val BLOCKLISTED = 6
    const val DELETED = 7              // was on Plex, since removed: can be requested again
}

/** Seerr's MediaRequestStatus: where one request stands. */
object RequestStatus {
    const val PENDING = 1
    const val APPROVED = 2
    const val DECLINED = 3
    const val FAILED = 4
    const val COMPLETED = 5
}

/** Seerr's permission bits (server/lib/permissions.ts); ADMIN passes every check. */
object SeerrPermission {
    const val ADMIN = 2L
    const val MANAGE_REQUESTS = 16L
    const val REQUEST = 32L
    const val AUTO_APPROVE = 128L
    const val AUTO_APPROVE_MOVIE = 256L
    const val AUTO_APPROVE_TV = 512L
    const val REQUEST_MOVIE = 262144L
    const val REQUEST_TV = 524288L
}

/** A movie or show as Seerr lists it (discover, search, details); ids are TMDB ids. */
data class SeerrTitle(
    val tmdbId: Int,
    val mediaType: String,          // "movie" / "tv"
    val title: String,
    val year: Int?,
    val posterPath: String?,
    val backdropPath: String?,
    val overview: String?,
    val voteAverage: Double?,
    val status: Int,                // MediaStatus
    /** The Plex ratingKey once it's on Plex (on Seerr's Plex server). */
    val ratingKey: String?
) {
    val key: String get() = "$mediaType:$tmdbId"
    val isMovie: Boolean get() = mediaType == "movie"
}

data class SeerrSeason(
    val number: Int,
    val name: String,
    val episodeCount: Int,
    val airDate: String?,
    val status: Int                 // MediaStatus of this season on Plex
)

data class SeerrRequest(
    val id: Int,
    val status: Int,                // RequestStatus
    val mediaType: String,
    val tmdbId: Int,
    val mediaStatus: Int,           // MediaStatus of the title
    val ratingKey: String?,
    val requestedById: Int?,
    val requestedByName: String?,
    val seasons: List<Int>,
    val createdAt: String?
)

/** One episode as TMDB lists it (Seerr's /tv/{id}/season/{n}). */
data class SeerrEpisode(
    val season: Int,
    val number: Int,
    val name: String,
    val airDate: String?,
    val overview: String?
)

/** A movie's or show's own page: the title plus what can still be requested and who asked for what. */
data class SeerrDetails(
    val title: SeerrTitle,
    val tagline: String?,
    val runtimeMin: Int?,
    val genres: List<String>,
    val seasons: List<SeerrSeason>,
    val requests: List<SeerrRequest>,
    val certification: String? = null,
    /** Directors (movie) or creators (series). */
    val directors: List<String> = emptyList(),
    val cast: List<SeerrPerson> = emptyList(),
    val trailerUrl: String? = null
) {
    /** Seasons with episodes (season 0, specials, not counted). */
    val seasonCount: Int get() = seasons.count { it.number > 0 }
}

data class SeerrUser(val id: Int, val displayName: String, val permissions: Long) {
    private fun has(bit: Long) = (permissions and SeerrPermission.ADMIN) != 0L || (permissions and bit) != 0L

    val canManageRequests: Boolean get() = has(SeerrPermission.MANAGE_REQUESTS)

    fun canRequest(movie: Boolean): Boolean =
        has(SeerrPermission.REQUEST) || has(if (movie) SeerrPermission.REQUEST_MOVIE else SeerrPermission.REQUEST_TV)

    /** Seerr approves this user's requests by itself. */
    fun autoApproves(movie: Boolean): Boolean =
        has(SeerrPermission.AUTO_APPROVE) || has(if (movie) SeerrPermission.AUTO_APPROVE_MOVIE else SeerrPermission.AUTO_APPROVE_TV)
}

/** Requests left in the quota window; [limit] null = no limit. TV counts seasons. */
data class SeerrQuotaPart(val limit: Int?, val remaining: Int?, val days: Int?)
data class SeerrQuota(val movie: SeerrQuotaPart, val tv: SeerrQuotaPart)

/** Seerr's public settings (no sign-in needed). */
data class SeerrSettings(
    val hideAvailable: Boolean,
    val partialRequests: Boolean,
    val specialEpisodes: Boolean
)

data class SeerrPage<T>(val items: List<T>, val page: Int, val totalPages: Int) {
    val hasMore: Boolean get() = page < totalPages
}

/** Seerr refused or failed; [message] is Seerr's own explanation when it gave one. */
open class SeerrException(val code: Int, message: String) : Exception(message)

/** Signed in to Plex, but this Plex user isn't a Seerr user (not imported, or no access to the server). */
class SeerrNotAUserException : SeerrException(403, "This Plex user isn't set up in Seerr. Ask the admin to import you (Seerr › Users).")

/** No Seerr server linked yet (Discover shows "Link your Seerr server"). */
class SeerrNotLinkedException : SeerrException(0, "Link your Seerr server to discover and request titles.")

/** How the app signs in to the linked Seerr (AppPrefs.seerrAuth). */
enum class SeerrAuth(val id: String) {
    PLEX("plex"), LOCAL("local"), API_KEY("apikey");

    companion object {
        fun of(id: String?): SeerrAuth = entries.firstOrNull { it.id == id } ?: PLEX
    }
}
