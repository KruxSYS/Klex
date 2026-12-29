package com.kruxsys.klex.jellyfin

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * What this device plays, as the player's own checks found it ([com.kruxsys.klex.playback.DirectPlay]),
 * for Jellyfin's DeviceProfile. Pure data so the profile is testable.
 */
data class JellyfinCaps(
    /** Video codecs the device decodes at the file's size, in Jellyfin's names ("h264", "hevc", …). */
    val videoCodecs: List<String>,
    /** Audio codecs it decodes or may pass through ("aac", "ac3", …). */
    val audioCodecs: List<String>,
    /** The quality setting's limit in bits per second, or null for Original/Auto. */
    val maxBitrate: Long?,
    /** The quality setting's height limit (720, 1080 …), or null. */
    val maxHeight: Int?,
    /** HDR may reach the screen; off asks Jellyfin for SDR. */
    val hdr: Boolean,
    /** The highest channel count wanted from a conversion. */
    val maxAudioChannels: Int = 6,
    /** 8 when this video has more bits than the device decodes, so it is converted rather than copied. */
    val maxBitDepth: Int? = null
)

/** The DeviceProfile and the PlaybackInfo request body. */
object JellyfinProfile {
    /** Original / Auto: no limit of our own, but Jellyfin wants a number. */
    const val UNLIMITED_BITRATE = 200_000_000L

    private val TEXT_SUBTITLES = listOf("srt", "subrip", "vtt", "webvtt")
    private val BURNED_SUBTITLES = listOf("ass", "ssa", "pgssub", "pgs", "dvdsub", "dvd_subtitle", "dvbsub", "vobsub", "sub", "mov_text")

    /**
     * The profile: when [directContainer] is given (the player already found it can play the file as it
     * is), one DirectPlayProfile for exactly that file; otherwise none, so Jellyfin converts. Conversions
     * are HLS (ts) in the codecs this device decodes. Text subtitles come as files beside the stream
     * (the player shows them), everything else is burned in.
     */
    fun deviceProfile(
        caps: JellyfinCaps,
        directContainer: String? = null,
        directVideo: String? = null,
        directAudio: String? = null,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): JSONObject {
        val video = caps.videoCodecs.ifEmpty { listOf("h264") }
        val audio = caps.audioCodecs.ifEmpty { listOf("aac") }
        val direct = JSONArray()
        if (directContainer != null) {
            direct.put(JSONObject().apply {
                put("Type", "Video")
                put("Container", directContainer)
                directVideo?.let { put("VideoCodec", it) }
                directAudio?.let { put("AudioCodec", it) }
            })
        }
        val transcoding = JSONArray().put(JSONObject().apply {
            put("Type", "Video")
            put("Container", "ts")
            put("Protocol", "hls")
            put("Context", "Streaming")
            // HEVC first when the device decodes it, so 4K HEVC can be copied rather than re-encoded.
            put("VideoCodec", video.filter { it == "hevc" || it == "h264" }.ifEmpty { listOf("h264") }.joinToString(","))
            put("AudioCodec", audio.filter { it in listOf("aac", "ac3", "eac3", "mp3", "opus", "flac") }.ifEmpty { listOf("aac") }.joinToString(","))
            put("MaxAudioChannels", caps.maxAudioChannels.toString())
            put("BreakOnNonKeyFrames", true)
            put("MinSegments", 1)
        })
        val codecProfiles = JSONArray()
        val conditions = JSONArray()
        caps.maxHeight?.let { conditions.put(condition("LessThanEqual", "Height", it.toString())) }
        caps.maxBitDepth?.let { conditions.put(condition("LessThanEqual", "VideoBitDepth", it.toString())) }
        // HDR off: only SDR video, so Jellyfin tone-maps (when it can) instead of copying HDR.
        // Emby has no VideoRangeType condition; its VideoRange is "SDR" for SDR video.
        if (!caps.hdr) {
            if (dialect == MbDialect.EMBY) conditions.put(condition("Equals", "VideoRange", "SDR"))
            else conditions.put(condition("EqualsAny", "VideoRangeType", "SDR"))
        }
        if (conditions.length() > 0) {
            codecProfiles.put(JSONObject().put("Type", "Video").put("Conditions", conditions))
        }
        val subtitles = JSONArray()
        TEXT_SUBTITLES.forEach { subtitles.put(JSONObject().put("Format", it).put("Method", "External")) }
        BURNED_SUBTITLES.forEach { subtitles.put(JSONObject().put("Format", it).put("Method", "Encode")) }
        return JSONObject().apply {
            put("Name", "Klex")
            put("MaxStreamingBitrate", caps.maxBitrate ?: UNLIMITED_BITRATE)
            put("MaxStaticBitrate", UNLIMITED_BITRATE)
            put("DirectPlayProfiles", direct)
            put("TranscodingProfiles", transcoding)
            put("CodecProfiles", codecProfiles)
            put("ContainerProfiles", JSONArray())
            put("SubtitleProfiles", subtitles)
        }
    }

    private fun condition(op: String, property: String, value: String) = JSONObject()
        .put("Condition", op).put("Property", property).put("Value", value).put("IsRequired", true)

    /**
     * The `POST /Items/{id}/PlaybackInfo` body. [subtitleIndex] is a subtitle Jellyfin should burn in
     * (null: none, the player shows any text subtitle itself); [audioIndex] the chosen audio stream.
     */
    fun playbackInfoBody(
        userId: String,
        mediaSourceId: String?,
        profile: JSONObject,
        startMs: Long,
        audioIndex: Int?,
        subtitleIndex: Int?,
        allowDirect: Boolean,
        maxBitrate: Long?,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): JSONObject = JSONObject().apply {
        put("UserId", userId)
        mediaSourceId?.let { put("MediaSourceId", it) }
        put("DeviceProfile", profile)
        put("MaxStreamingBitrate", maxBitrate ?: UNLIMITED_BITRATE)
        put("StartTimeTicks", JellyfinTicks.fromMs(startMs))
        audioIndex?.let { put("AudioStreamIndex", it) }
        put("SubtitleStreamIndex", subtitleIndex ?: -1)
        put("EnableDirectPlay", allowDirect)
        put("EnableDirectStream", allowDirect)
        put("EnableTranscoding", true)
        put("AllowVideoStreamCopy", true)
        put("AllowAudioStreamCopy", true)
        put("AutoOpenLiveStream", false)
        // Emby counts the request as the start of playback only with this (its PlaybackInfoRequest has it).
        if (dialect == MbDialect.EMBY) put("IsPlayback", true)
    }
}

/** What to play, from a PlaybackInfo reply. */
sealed interface JellyfinDecision {
    val playSessionId: String?
    val mediaSourceId: String?

    /** The file itself, `/Videos/{id}/stream?static=true…`. */
    data class Direct(val path: String, override val playSessionId: String?, override val mediaSourceId: String?) : JellyfinDecision

    /** Jellyfin's HLS conversion; [path] has had its token removed (the player sends the header). */
    data class Transcode(val path: String, override val playSessionId: String?, override val mediaSourceId: String?, val reasons: String?) : JellyfinDecision

    /** Jellyfin can't make a stream ([reason] in plain words). */
    data class Fail(val reason: String, override val playSessionId: String? = null, override val mediaSourceId: String? = null) : JellyfinDecision

    companion object {
        /**
         * The reply's first media source: direct play when the player wanted it ([wantDirect]) and Jellyfin
         * agrees; otherwise its transcoding URL; otherwise a failure with Jellyfin's error code.
         */
        fun choose(reply: JSONObject, itemId: String, wantDirect: Boolean, dialect: MbDialect = MbDialect.JELLYFIN): JellyfinDecision {
            val session = reply.str("PlaySessionId")
            reply.str("ErrorCode")?.let { return Fail(errorText(it, dialect), session) }
            val source = reply.optJSONArray("MediaSources")?.optJSONObject(0)
                ?: return Fail("The server sent nothing to play.", session)
            val sourceId = source.str("Id")
            if (wantDirect && source.optBoolean("SupportsDirectPlay", false)) {
                val path = buildString {
                    append("/Videos/").append(itemId).append("/stream?static=true")
                    sourceId?.let { append("&MediaSourceId=").append(JellyfinQuery.enc(it)) }
                    session?.let { append("&PlaySessionId=").append(JellyfinQuery.enc(it)) }
                    source.str("ETag")?.let { append("&Tag=").append(JellyfinQuery.enc(it)) }
                }
                return Direct(path, session, sourceId)
            }
            val url = source.str("TranscodingUrl")
                ?: return Fail(if (wantDirect) "This file can't be played or converted." else "The server can't convert this file.", session, sourceId)
            val path = stripToken(url)
            val reasons = Regex("[?&]TranscodeReasons=([^&]*)").find(path)?.groupValues?.get(1)
            return Transcode(path, session, sourceId, reasons)
        }

        /** Jellyfin's PlaybackInfo error codes in plain words. */
        fun errorText(code: String, dialect: MbDialect = MbDialect.JELLYFIN): String = when (code) {
            "NotAllowed" -> "Your ${dialect.product} account isn't allowed to play this."
            "NoCompatibleStream" -> "The server can't make a stream this device plays."
            "RateLimitExceeded" -> "The server's streaming limit is reached; try again later."
            else -> "The server can't play this ($code)."
        }

        /**
         * Removes the token Jellyfin writes into its own URLs (`api_key` on 10.10, `ApiKey` on 10.11+):
         * the header carries it, and 12.x refuses a request that has both.
         */
        fun stripToken(url: String): String {
            val q = url.indexOf('?')
            if (q < 0) return url
            val kept = url.substring(q + 1).split('&').filter { part ->
                val name = part.substringBefore('=').lowercase(Locale.ROOT)
                part.isNotEmpty() && name != "api_key" && name != "apikey"
            }
            return url.substring(0, q) + if (kept.isEmpty()) "" else "?" + kept.joinToString("&")
        }
    }
}

/** Bodies of the `/Sessions/Playing*` reports (positions in ticks). */
object JellyfinReports {
    fun body(
        itemId: String,
        mediaSourceId: String?,
        playSessionId: String?,
        positionMs: Long,
        paused: Boolean,
        direct: Boolean,
        audioIndex: Int?,
        subtitleIndex: Int?,
        event: String? = null
    ): JSONObject = JSONObject().apply {
        put("ItemId", itemId)
        mediaSourceId?.let { put("MediaSourceId", it) }
        playSessionId?.let { put("PlaySessionId", it) }
        put("PositionTicks", JellyfinTicks.fromMs(positionMs))
        put("IsPaused", paused)
        put("IsMuted", false)
        put("CanSeek", true)
        put("PlayMethod", if (direct) "DirectPlay" else "Transcode")
        audioIndex?.let { put("AudioStreamIndex", it) }
        put("SubtitleStreamIndex", subtitleIndex ?: -1)
        event?.let { put("EventName", it) }
    }
}
