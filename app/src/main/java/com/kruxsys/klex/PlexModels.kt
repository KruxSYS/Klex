package com.kruxsys.klex

import java.net.URLEncoder

/** Which kind of media server the app is signed in to; one is active at a time. */
enum class Backend { PLEX, JELLYFIN, EMBY }

data class PlexServer(
    val name: String,
    val clientIdentifier: String,
    val baseUrl: String,
    /** Addresses to try, best first: [PlexConnections.candidates] of [connections] under the policy in use. */
    val candidates: List<String>,
    val accessToken: String, // per-server token from plex.tv resources
    /** Every address plex.tv lists for the server (Settings › Plex connection picks from these). */
    val connections: List<PlexConnection> = emptyList(),
    /**
     * A Jellyfin server is one too: [clientIdentifier] `jf:<ServerId>` (the id rooms are scoped by),
     * [baseUrl] the address the user entered, [accessToken] the Jellyfin token.
     */
    val kind: Backend = Backend.PLEX
) {
    val isJellyfin: Boolean get() = kind == Backend.JELLYFIN
    val isEmby: Boolean get() = kind == Backend.EMBY
    val isPlex: Boolean get() = kind == Backend.PLEX

    /** Jellyfin or Emby: the MediaBrowser family, played through PlaybackInfo ([com.kruxsys.klex.jellyfin.MbDialect]). */
    val isMediaBrowser: Boolean get() = kind == Backend.JELLYFIN || kind == Backend.EMBY
}

data class PlexSection(
    val key: String,      // section id
    val title: String,    // Movies / TV Shows etc.
    val type: String,     // movie / show / artist / photo ...
    /** The [PlexServer.clientIdentifier] it belongs to (several sources: section keys repeat across servers). */
    val serverId: String? = null
)

/** A library item as shown in grids, hub rows and search results: movie, show, season or episode. */
data class PlexItem(
    val ratingKey: String,
    val title: String,
    val type: String,                      // movie / show / season / episode ...
    /** Plex's sort title ("Matrix" for "The Matrix"); the A–Z strip's letter comes from it. */
    val titleSort: String? = null,
    val year: Int? = null,
    val thumb: String? = null,             // poster or episode still (relative path)
    val art: String? = null,               // backdrop
    val summary: String? = null,
    val durationMs: Long? = null,
    val viewOffsetMs: Long = 0L,
    val viewCount: Int = 0,
    val leafCount: Int? = null,            // shows/seasons: number of episodes
    val viewedLeafCount: Int? = null,
    val grandparentTitle: String? = null,  // episode: show title
    val grandparentThumb: String? = null,  // episode: show poster
    val parentIndex: Int? = null,          // episode: season number
    val index: Int? = null,                // episode number / season number
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val addedAt: Long? = null,
    val contentRating: String? = null,
    val rating: Double? = null,
    /** Replaces the card's second line (e.g. who's watching, on the Activity screen). */
    val caption: String? = null,
    /**
     * Absolute artwork for a title that isn't on the Plex server (Seerr's TMDB posters), used instead of
     * [thumb]/[art]. Such a card has no Plex options (mark watched).
     */
    val imageUrl: String? = null,
    /** A short label in the card's corner (Seerr: Available / Requested ...), on [badgeColor] (a colour resource). */
    val badge: String? = null,
    val badgeColor: Int? = null,
    /**
     * The [PlexServer.clientIdentifier] this item came from (stamped by the activity on every fetch), so a
     * card opens and plays on its own server when several sources are signed in. Null = the current server.
     */
    val serverId: String? = null,
    /** Provider ids for merging copies across servers: "imdb" → "tt…", "tmdb" → "603", "tvdb" → "…". */
    val guids: Map<String, String> = emptyMap(),
    /** When the user last watched it (epoch seconds), to pick the newest copy's state. */
    val lastViewedAt: Long? = null,
    /** A merged item's copies on other servers (each with its own [serverId]); empty for a plain item. */
    val copies: List<PlexItem> = emptyList()
) {
    val isWatched: Boolean
        get() = if (leafCount != null && leafCount > 0) {
            viewedLeafCount != null && viewedLeafCount >= leafCount
        } else {
            viewCount > 0 && viewOffsetMs <= 0L
        }

    /** Resume progress 0..1 for a partly watched movie/episode, null otherwise. */
    val progress: Float?
        get() {
            val dur = durationMs ?: return null
            if (dur <= 0L || viewOffsetMs <= 0L) return null
            return (viewOffsetMs.toFloat() / dur).coerceIn(0f, 1f)
        }

    /** Unwatched episodes left in a show/season, null when not applicable or none. */
    val unwatchedCount: Int?
        get() {
            val leaves = leafCount ?: return null
            val viewed = viewedLeafCount ?: return null
            return (leaves - viewed).takeIf { it > 0 }
        }
}

/** A row of items from /hubs (Continue Watching, Recently Added, ...). */
data class PlexHub(
    val identifier: String,
    val key: String?,        // endpoint for the full list ("See all")
    val title: String,
    val type: String,
    val more: Boolean,
    val items: List<PlexItem>
)

data class PlexGenre(val id: String, val title: String)

/** An audio or subtitle stream of the playing part. */
data class PlexStream(
    val id: String,
    val streamType: Int,     // AUDIO or SUBTITLE
    val language: String?,   // "English"
    val languageCode: String?, // "eng"
    val title: String?,      // Plex displayTitle, e.g. "English (AAC Stereo)"
    val codec: String?,
    val selected: Boolean,
    val isDefault: Boolean,
    val forced: Boolean,
    val channels: Int?,
    val key: String?,        // a subtitle Plex serves as a file (external, or extracted text)
    val streamIndex: Int? = null, // position in the file; null for external subtitle files
    /** The server's text calls this audio track Dolby Atmos ([com.kruxsys.klex.playback.AudioLabels.isAtmos]). */
    val atmos: Boolean = false
) {
    val label: String get() = title ?: language ?: "Track $id"

    /** What a remembered language preference is stored as. */
    val languageKey: String? get() = languageCode ?: language

    fun matchesLanguage(key: String): Boolean =
        key.equals(languageCode, ignoreCase = true) || key.equals(language, ignoreCase = true)

    companion object {
        const val AUDIO = 2
        const val SUBTITLE = 3
    }
}

/** An intro/credits marker from Plex (includeMarkers=1). */
/** A chapter in the file (Plex `<Chapter>`), for the Chapters list and the time bar. */
data class PlexChapter(
    val index: Int,
    val title: String?,
    val startMs: Long,
    val endMs: Long?
)

data class PlexMarker(
    val type: String,        // "intro" / "credits"
    val startMs: Long,
    val endMs: Long,
    val final: Boolean       // credits that run to the end, as opposed to a mid-show tag
)

/** Sort and filters for a library grid (server-side, see PlexApi.fetchSectionItemsPaged). */
data class LibraryQuery(
    val sort: String = SORT_TITLE,
    val unwatched: Boolean = false,
    val inProgress: Boolean = false,
    val genreId: String? = null
) {
    val isTitleSort: Boolean get() = sort == SORT_TITLE

    fun toQueryString(): String = buildString {
        append("sort=").append(URLEncoder.encode(sort, "UTF-8"))
        if (unwatched) append("&unwatched=1")
        if (inProgress) append("&inProgress=1")
        genreId?.let { append("&genre=").append(URLEncoder.encode(it, "UTF-8")) }
    }

    companion object {
        const val SORT_TITLE = "titleSort:asc"
        const val SORT_ADDED = "addedAt:desc"
        const val SORT_YEAR = "year:desc"
        const val SORT_RATING = "rating:desc"
    }
}

/**
 * Extra playback-relevant fields we fetch on demand for the clicked item.
 */
data class PlexPlaybackMeta(
    val ratingKey: String,
    val type: String,
    val title: String,
    val durationMs: Long?,
    val mediaContainer: String?, // mkv/mp4 etc.
    val videoCodec: String?,
    val audioCodec: String?,
    val partKey: String?,        // /library/parts/XXXX/file.ext
    val partId: String?,          // "XXXX"
    val viewOffsetMs: Long?,
    val viewedBefore: Boolean?,


    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,

    val grandparentTitle: String? = null,  // series title
    val parentIndex: Int? = null,          // season number
    val index: Int? = null,                // episode number
    val seriesTitle: String? = null,       // optional fallback

    // Sent in the host media payload so web viewers can resolve the item (webui resolveRatingKey)
    val parentTitle: String? = null,       // season title
    val year: Int? = null,
    val guid: String? = null,              // e.g. plex://episode/...

    // Details screen and player
    val summary: String? = null,
    val thumb: String? = null,
    val art: String? = null,
    val grandparentThumb: String? = null,
    val contentRating: String? = null,
    val rating: Double? = null,
    val videoResolution: String? = null,   // "1080", "4k", ...
    // The file itself, so the quality list never offers more than the source (webui meta.source)
    val sourceWidth: Int? = null,
    val sourceHeight: Int? = null,
    val sourceBitrateKbps: Int? = null,
    val doviProfile: Int? = null,          // Dolby Vision profile of the video stream, if any
    // Plex's DOVI configuration record (DOVIBLCompatID, DOVIELPresent, DOVIRPUPresent); null when not reported.
    val doviBlCompatId: Int? = null,       // 6 = HDR10 base layer (P7 / P8.1), 4 = HLG, 2 = SDR, 0 = none (P5)
    val doviElPresent: Boolean? = null,    // an enhancement layer: Profile 7 (dual layer)
    val doviRpuPresent: Boolean? = null,
    val videoColorTrc: String? = null,     // transfer: "smpte2084" (HDR10 / PQ), "arib-std-b67" (HLG), "bt709", ...
    val videoBitDepth: Int? = null,
    val markers: List<PlexMarker> = emptyList(),
    val streams: List<PlexStream> = emptyList(),
    val chapters: List<PlexChapter> = emptyList(),
    /** The part has Plex preview thumbnails (`indexes="sd"`), for scrubbing. */
    val hasPreviewThumbs: Boolean = false,
    /** The part's file size in bytes (Part `size`), for downloads. */
    val partSize: Long? = null,
    val audioChannels: Int? = null
) {
    /** The kind of HDR the video has, or null for SDR. */
    val hdrFormat: String?
        get() = when {
            doviProfile != null -> "Dolby Vision"
            videoColorTrc.equals("smpte2084", ignoreCase = true) -> "HDR10"
            videoColorTrc.equals("arib-std-b67", ignoreCase = true) -> "HLG"
            else -> null
        }

    val isHdr: Boolean get() = hdrFormat != null
}
