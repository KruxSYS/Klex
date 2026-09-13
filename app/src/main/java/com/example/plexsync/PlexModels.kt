package com.example.plexsync

data class PlexServer(
    val name: String,
    val clientIdentifier: String,
    val baseUrl: String,
    val candidates: List<String>,
    val accessToken: String // per-server token from plex.tv resources
)

data class PlexSection(
    val key: String,      // section id
    val title: String,    // Movies / TV Shows etc.
    val type: String      // movie / show / artist / photo ...
)

data class PlexMediaItem(
    val ratingKey: String,
    val title: String,
    val type: String,     // movie / episode / show ...
    val year: String?,
    val thumb: String?,   // poster path (relative)
    val summary: String?
)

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
    val guid: String? = null               // e.g. plex://episode/...
)