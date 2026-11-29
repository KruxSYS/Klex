package com.kruxsys.klex.downloads

import org.json.JSONArray
import org.json.JSONObject

/** A subtitle file kept beside a download (a Plex sidecar srt/vtt), in the item's `subs/` folder. */
data class SubtitleFile(
    val streamId: String,
    val language: String?,
    val languageCode: String?,
    val codec: String?,
    val title: String?,
    val file: String
)

/** Progress made while offline, sent to Plex on the next successful contact with its server. */
data class PendingReport(
    val posMs: Long,
    val durMs: Long?,
    val atMs: Long,
    /** Played to [OfflineProgress.WATCHED_FRACTION] or further: Plex gets a scrobble (watched). */
    val scrobble: Boolean
)

/**
 * What Klex knows about one download, kept as `items/<id>/record.json` beside the poster, subtitles and Plex
 * metadata. ✅ Never holds a token or a server address: the file is fetched through a `klex://` stand-in URI
 * that is resolved at request time (see [DownloadUrls]).
 */
data class DownloadRecord(
    val id: String,
    val serverId: String,
    val serverName: String?,
    val ratingKey: String,
    /** "movie" or "episode". */
    val type: String,
    val title: String,
    val showTitle: String? = null,
    val showRatingKey: String? = null,
    val seasonRatingKey: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val year: Int? = null,
    val durationMs: Long? = null,
    val partId: String,
    /** Plex's part path, e.g. /library/parts/1/1600000000/file.mkv (no host, no token). */
    val partKey: String,
    val sizeBytes: Long,
    /** "1080p HEVC · EAC3 5.1". */
    val quality: String? = null,
    /** File name of the poster inside the item folder, when it was saved. */
    val poster: String? = null,
    val subtitles: List<SubtitleFile> = emptyList(),
    val addedAt: Long,
    val resumeMs: Long = 0L,
    val watched: Boolean = false,
    val pendingReport: PendingReport? = null,
    /** Its size has been added to the lifetime "downloaded to date" counter. */
    val counted: Boolean = false,
    /** Why the last attempt failed, in words; null when it didn't. */
    val failure: String? = null
) {
    val isEpisode: Boolean get() = type == "episode"

    /** Groups a show's episodes; the server is part of it, so the same show on two servers stays apart. */
    val showKey: String? get() = if (isEpisode) "$serverId/${showRatingKey ?: showTitle.orEmpty()}" else null

    fun toJson(): JSONObject = JSONObject().apply {
        put("v", VERSION)
        put("id", id)
        put("serverId", serverId)
        putOpt("serverName", serverName)
        put("ratingKey", ratingKey)
        put("type", type)
        put("title", title)
        putOpt("showTitle", showTitle)
        putOpt("showRatingKey", showRatingKey)
        putOpt("seasonRatingKey", seasonRatingKey)
        putOpt("seasonNumber", seasonNumber)
        putOpt("episodeNumber", episodeNumber)
        putOpt("year", year)
        putOpt("durationMs", durationMs)
        put("partId", partId)
        put("partKey", partKey)
        put("sizeBytes", sizeBytes)
        putOpt("quality", quality)
        putOpt("poster", poster)
        put("subtitles", JSONArray().apply {
            for (s in subtitles) put(JSONObject().apply {
                put("streamId", s.streamId)
                putOpt("language", s.language)
                putOpt("languageCode", s.languageCode)
                putOpt("codec", s.codec)
                putOpt("title", s.title)
                put("file", s.file)
            })
        })
        put("addedAt", addedAt)
        put("resumeMs", resumeMs)
        put("watched", watched)
        pendingReport?.let { p ->
            put("pendingReport", JSONObject().apply {
                put("posMs", p.posMs)
                putOpt("durMs", p.durMs)
                put("atMs", p.atMs)
                put("scrobble", p.scrobble)
            })
        }
        put("counted", counted)
        putOpt("failure", failure)
    }

    companion object {
        const val VERSION = 1

        /** Reads a record; unknown fields are ignored and missing optional ones take their defaults. Null if unusable. */
        fun fromJson(o: JSONObject): DownloadRecord? {
            val id = o.str("id") ?: return null
            val serverId = o.str("serverId") ?: return null
            val ratingKey = o.str("ratingKey") ?: return null
            val partId = o.str("partId") ?: return null
            val partKey = o.str("partKey") ?: return null
            val subs = o.optJSONArray("subtitles")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val s = a.optJSONObject(i) ?: return@mapNotNull null
                    SubtitleFile(
                        streamId = s.str("streamId") ?: return@mapNotNull null,
                        language = s.str("language"),
                        languageCode = s.str("languageCode"),
                        codec = s.str("codec"),
                        title = s.str("title"),
                        file = s.str("file") ?: return@mapNotNull null
                    )
                }
            }.orEmpty()
            val pending = o.optJSONObject("pendingReport")?.let { p ->
                PendingReport(
                    posMs = p.optLong("posMs", 0L),
                    durMs = p.longOrNull("durMs"),
                    atMs = p.optLong("atMs", 0L),
                    scrobble = p.optBoolean("scrobble", false)
                )
            }
            return DownloadRecord(
                id = id,
                serverId = serverId,
                serverName = o.str("serverName"),
                ratingKey = ratingKey,
                type = o.str("type") ?: "movie",
                title = o.str("title") ?: "(untitled)",
                showTitle = o.str("showTitle"),
                showRatingKey = o.str("showRatingKey"),
                seasonRatingKey = o.str("seasonRatingKey"),
                seasonNumber = o.intOrNull("seasonNumber"),
                episodeNumber = o.intOrNull("episodeNumber"),
                year = o.intOrNull("year"),
                durationMs = o.longOrNull("durationMs"),
                partId = partId,
                partKey = partKey,
                sizeBytes = o.optLong("sizeBytes", 0L),
                quality = o.str("quality"),
                poster = o.str("poster"),
                subtitles = subs,
                addedAt = o.optLong("addedAt", 0L),
                resumeMs = o.optLong("resumeMs", 0L),
                watched = o.optBoolean("watched", false),
                pendingReport = pending,
                counted = o.optBoolean("counted", false),
                failure = o.str("failure")
            )
        }

        fun fromJsonText(text: String): DownloadRecord? = runCatching { fromJson(JSONObject(text)) }.getOrNull()

        private fun JSONObject.str(name: String): String? =
            if (has(name) && !isNull(name)) optString(name).takeIf { it.isNotEmpty() } else null

        private fun JSONObject.intOrNull(name: String): Int? =
            if (has(name) && !isNull(name)) optInt(name) else null

        private fun JSONObject.longOrNull(name: String): Long? =
            if (has(name) && !isNull(name)) optLong(name) else null
    }
}
