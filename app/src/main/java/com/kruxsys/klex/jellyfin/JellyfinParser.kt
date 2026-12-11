package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.PlexChapter
import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexGenre
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexMarker
import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexRating
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexSection
import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.playback.AudioLabels
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.Locale

/**
 * Pure mapping of Jellyfin's JSON (BaseItemDto and friends) into the Plex-shaped models the screens and
 * the player use, so the UI is shared. Tested with sanitised fixtures in `src/test/resources/jellyfin`.
 *
 * Ids: an item's `Id` is its `ratingKey`; an episode's `SeasonId` / `SeriesId` are its parent /
 * grandparent keys. Images are `jf:` paths ([JellyfinImages]).
 */
object JellyfinParser {

    /** Fields asked for on lists and items: what [item] / [details] / [playbackMeta] read. */
    const val ITEM_FIELDS = "PrimaryImageAspectRatio,SortName,Overview,Genres,DateCreated,ProductionYear," +
            "ChildCount,RecursiveItemCount,OfficialRating,CommunityRating,ParentId,ProviderIds"
    const val DETAIL_FIELDS = "$ITEM_FIELDS,People,Taglines,Studios,CriticRating,PremiereDate,MediaSources,MediaStreams,Chapters"

    const val MAX_PEOPLE = 30

    private val TYPES = mapOf("Movie" to "movie", "Series" to "show", "Season" to "season", "Episode" to "episode")

    /** Jellyfin's item type for a Plex one ("movie" → "Movie"). */
    fun jellyfinType(plexType: String): String? = TYPES.entries.firstOrNull { it.value == plexType }?.key

    // ------------------------------------------------------------------ lists

    /** `Items` of a query reply (or a bare array, as `/Items/Latest` answers), mapped, unknown types left out. */
    fun items(reply: Any?): List<PlexItem> = array(reply).mapNotNull(::item)

    /** `TotalRecordCount` of a query reply, else the number of items. */
    fun total(reply: Any?): Int = (reply as? JSONObject)?.optInt("TotalRecordCount", -1)?.takeIf { it >= 0 } ?: array(reply).size

    private fun array(reply: Any?): List<JSONObject> {
        val arr = when (reply) {
            is JSONArray -> reply
            is JSONObject -> reply.optJSONArray("Items") ?: JSONArray()
            else -> JSONArray()
        }
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
    }

    /** One card's worth of an item (movie, series, season or episode); null for anything else. */
    fun item(o: JSONObject): PlexItem? {
        val id = o.str("Id") ?: return null
        val type = TYPES[o.str("Type")] ?: return null
        val user = o.optJSONObject("UserData")
        val played = user?.optBoolean("Played", false) == true
        val position = JellyfinTicks.toMs(user?.longOrNull("PlaybackPositionTicks")) ?: 0L
        val isFolder = type == "show" || type == "season"
        val leaves = if (isFolder) o.intOrNull("RecursiveItemCount") ?: o.intOrNull("ChildCount") else null
        val unplayed = user?.intOrNull("UnplayedItemCount")
        return PlexItem(
            ratingKey = id,
            title = o.str("Name") ?: "Untitled",
            type = type,
            titleSort = o.str("SortName"),
            year = o.intOrNull("ProductionYear"),
            thumb = primary(o),
            art = backdrop(o),
            summary = o.str("Overview"),
            durationMs = JellyfinTicks.toMs(o.longOrNull("RunTimeTicks")),
            viewOffsetMs = if (played) 0L else position,
            // ✅ Plex's "watched" is a view count with no resume point; Jellyfin's Played flag is the truth
            // (a PlayCount with Played false means it was marked unwatched again).
            viewCount = if (played) (user?.intOrNull("PlayCount") ?: 0).coerceAtLeast(1) else 0,
            leafCount = leaves,
            viewedLeafCount = if (leaves != null && unplayed != null) (leaves - unplayed).coerceAtLeast(0) else if (played && leaves != null) leaves else null,
            grandparentTitle = o.str("SeriesName"),
            grandparentThumb = JellyfinImages.path(o.str("SeriesId"), "Primary", o.str("SeriesPrimaryImageTag")),
            parentIndex = if (type == "episode") o.intOrNull("ParentIndexNumber") else null,
            index = o.intOrNull("IndexNumber"),
            parentRatingKey = when (type) {
                "episode" -> o.str("SeasonId") ?: o.str("ParentId")
                "season" -> o.str("SeriesId") ?: o.str("ParentId")
                else -> null
            },
            grandparentRatingKey = if (type == "episode") o.str("SeriesId") else null,
            addedAt = o.str("DateCreated")?.let(::epochSeconds),
            contentRating = o.str("OfficialRating"),
            rating = o.doubleOrNull("CommunityRating"),
            guids = providerIds(o),
            lastViewedAt = user?.str("LastPlayedDate")?.let(::epochSeconds)
        )
    }

    /**
     * `ProviderIds` as the merge keys want them: lower-case provider → id ("imdb" → "tt0133093", "tmdb" →
     * "603", "tvdb" → "…"); blank, zero and unknown providers left out.
     */
    fun providerIds(o: JSONObject): Map<String, String> {
        val ids = o.optJSONObject("ProviderIds") ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (name in ids.keys()) {
            val provider = name.lowercase(Locale.ROOT).takeIf { it in PROVIDERS } ?: continue
            val v = ids.optString(name).trim()
            if (v.isNotEmpty() && v != "0") out[provider] = v
        }
        return out
    }

    private val PROVIDERS = setOf("imdb", "tmdb", "tvdb")

    /** The user's views that Klex can browse: movie and TV libraries, as sections. */
    fun sections(reply: Any?): List<PlexSection> = array(reply).mapNotNull { v ->
        val id = v.str("Id") ?: return@mapNotNull null
        val type = when (v.str("CollectionType")?.lowercase(Locale.ROOT)) {
            "movies" -> "movie"
            "tvshows" -> "show"
            else -> return@mapNotNull null
        }
        PlexSection(key = id, title = v.str("Name") ?: "Library", type = type)
    }

    fun genres(reply: Any?): List<PlexGenre> = array(reply).mapNotNull { g ->
        PlexGenre(id = g.str("Id") ?: return@mapNotNull null, title = g.str("Name") ?: return@mapNotNull null)
    }

    fun seasons(reply: Any?): List<PlexSeason> = array(reply).mapNotNull { s ->
        val id = s.str("Id") ?: return@mapNotNull null
        val user = s.optJSONObject("UserData")
        val leaves = s.intOrNull("RecursiveItemCount") ?: s.intOrNull("ChildCount")
        val unplayed = user?.intOrNull("UnplayedItemCount")
        PlexSeason(
            ratingKey = id,
            title = s.str("Name") ?: "Season",
            index = s.intOrNull("IndexNumber"),
            thumb = JellyfinImages.path(id, "Primary", s.optJSONObject("ImageTags")?.str("Primary"))
                ?: JellyfinImages.path(s.str("SeriesId"), "Primary", s.str("SeriesPrimaryImageTag")),
            leafCount = leaves,
            viewedLeafCount = if (leaves != null && unplayed != null) (leaves - unplayed).coerceAtLeast(0) else null
        )
    }.sortedWith(compareBy<PlexSeason> { it.index ?: Int.MAX_VALUE }.thenBy { it.title })

    fun episodes(reply: Any?): List<PlexEpisode> = array(reply).mapNotNull { e ->
        if (e.str("Type") != "Episode") return@mapNotNull null
        val id = e.str("Id") ?: return@mapNotNull null
        val user = e.optJSONObject("UserData")
        val played = user?.optBoolean("Played", false) == true
        PlexEpisode(
            ratingKey = id,
            title = e.str("Name") ?: "Episode",
            seasonIndex = e.intOrNull("ParentIndexNumber"),
            episodeIndex = e.intOrNull("IndexNumber"),
            thumb = primary(e),
            isWatched = played,
            durationMs = JellyfinTicks.toMs(e.longOrNull("RunTimeTicks")),
            viewOffsetMs = if (played) 0L else JellyfinTicks.toMs(user?.longOrNull("PlaybackPositionTicks")) ?: 0L,
            summary = e.str("Overview"),
            lastViewedAt = user?.str("LastPlayedDate")?.let(::epochSeconds)
        )
    }.sortedWith(compareBy<PlexEpisode> { it.episodeIndex ?: Int.MAX_VALUE }.thenBy { it.title })

    // ------------------------------------------------------------------ details

    fun details(o: JSONObject): PlexDetails? {
        val base = item(o) ?: return null
        val people = o.optJSONArray("People")?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it) } }.orEmpty()
        fun peopleOf(vararg types: String) = people.filter { p -> types.any { it.equals(p.str("Type"), ignoreCase = true) } }
            .take(MAX_PEOPLE)
            .map { p ->
                val pid = p.str("Id")
                PlexPerson(id = pid, name = p.str("Name") ?: "", role = p.str("Role"), thumb = JellyfinImages.path(pid, "Primary", p.str("PrimaryImageTag")))
            }
            .filter { it.name.isNotBlank() }
        val source = firstSource(o)
        val streams = source?.let(::streamsOf) ?: o.optJSONArray("MediaStreams")?.let(::objects).orEmpty()
        val video = streams.firstOrNull { it.str("Type") == "Video" }
        val audio = streams.filter { it.str("Type") == "Audio" }
        val defaultAudio = audio.firstOrNull { it.optBoolean("IsDefault") } ?: audio.firstOrNull()
        val subs = streams.filter { it.str("Type") == "Subtitle" }
        return PlexDetails(
            ratingKey = base.ratingKey,
            type = base.type,
            title = base.title,
            year = base.year,
            originallyAvailableAt = o.str("PremiereDate")?.take(10),
            durationMs = base.durationMs,
            contentRating = base.contentRating,
            studio = o.optJSONArray("Studios")?.optJSONObject(0)?.str("Name"),
            tagline = o.optJSONArray("Taglines")?.optString(0)?.takeIf { it.isNotBlank() },
            summary = base.summary,
            thumb = base.thumb,
            art = base.art,
            librarySectionId = null,
            ratings = ratings(o),
            viewCount = base.viewCount,
            viewOffsetMs = base.viewOffsetMs,
            leafCount = base.leafCount,
            viewedLeafCount = base.viewedLeafCount,
            childCount = if (base.type == "show") o.intOrNull("ChildCount") else null,
            genres = o.optJSONArray("Genres")?.let { g -> (0 until g.length()).mapNotNull { g.optString(it).takeIf(String::isNotBlank) } }.orEmpty(),
            directors = peopleOf("Director"),
            writers = peopleOf("Writer"),
            roles = peopleOf("Actor", "GuestStar"),
            videoResolution = video?.let { resolution(it.intOrNull("Width"), it.intOrNull("Height")) },
            hdrFormat = video?.let(::hdrFormat),
            audioCodec = defaultAudio?.str("Codec")?.lowercase(Locale.ROOT),
            audioChannels = defaultAudio?.intOrNull("Channels"),
            audioAtmos = defaultAudio?.let(::isAtmos) == true,
            audioLanguages = audio.mapNotNull { languageName(it.str("Language")) }.distinct(),
            subtitleLanguages = subs.mapNotNull { languageName(it.str("Language")) }.distinct()
        )
    }

    /** Critic score (Rotten Tomatoes' percentage in Jellyfin) and the community rating (0–10). */
    fun ratings(o: JSONObject): List<PlexRating> = listOfNotNull(
        o.doubleOrNull("CriticRating")?.takeIf { it > 0 }?.let { PlexRating("rottentomatoes://image.rating.ripe", it / 10.0, "critic") },
        o.doubleOrNull("CommunityRating")?.takeIf { it > 0 }?.let { PlexRating(null, it, "audience") }
    )

    // ------------------------------------------------------------------ playback

    /**
     * What the player needs about an item: its first media source's file, streams, chapters (and the
     * [segments] reply, if any, as intro/credits markers).
     */
    fun playbackMeta(o: JSONObject, segments: JSONObject? = null, dialect: MbDialect = MbDialect.JELLYFIN): PlexPlaybackMeta {
        val base = item(o) ?: throw IllegalArgumentException("Not a playable item")
        val source = firstSource(o)
        val sourceId = source?.str("Id") ?: base.ratingKey
        val streams = source?.let(::streamsOf) ?: o.optJSONArray("MediaStreams")?.let(::objects).orEmpty()
        val video = streams.firstOrNull { it.str("Type") == "Video" }
        val audio = streams.filter { it.str("Type") == "Audio" }
        val defaultAudioIndex = source?.intOrNull("DefaultAudioStreamIndex")
        val defaultAudio = audio.firstOrNull { it.intOrNull("Index") == defaultAudioIndex }
            ?: audio.firstOrNull { it.optBoolean("IsDefault") } ?: audio.firstOrNull()
        val duration = base.durationMs ?: JellyfinTicks.toMs(source?.longOrNull("RunTimeTicks"))
        // Jellyfin names the range in VideoRangeType; Emby in VideoRange + ExtendedVideoSubType.
        val range = video?.str("VideoRangeType") ?: video?.let(::embyRangeType).orEmpty()
        val user = o.optJSONObject("UserData")
        return PlexPlaybackMeta(
            ratingKey = base.ratingKey,
            type = base.type,
            title = base.title,
            durationMs = duration,
            mediaContainer = container(source?.str("Container") ?: o.str("Container")),
            videoCodec = video?.str("Codec")?.lowercase(Locale.ROOT),
            audioCodec = defaultAudio?.str("Codec")?.lowercase(Locale.ROOT),
            partKey = "/Videos/${base.ratingKey}/stream",
            partId = sourceId,
            viewOffsetMs = base.viewOffsetMs,
            viewedBefore = user?.optBoolean("Played", false),
            parentRatingKey = base.parentRatingKey,
            grandparentRatingKey = base.grandparentRatingKey,
            grandparentTitle = base.grandparentTitle,
            parentIndex = base.parentIndex,
            index = base.index,
            seriesTitle = base.grandparentTitle,
            parentTitle = o.str("SeasonName"),
            year = base.year,
            guid = null,
            summary = base.summary,
            thumb = base.thumb,
            art = base.art,
            grandparentThumb = base.grandparentThumb,
            contentRating = base.contentRating,
            rating = base.rating,
            videoResolution = video?.let { resolution(it.intOrNull("Width"), it.intOrNull("Height")) },
            sourceWidth = video?.intOrNull("Width"),
            sourceHeight = video?.intOrNull("Height"),
            sourceBitrateKbps = source?.intOrNull("Bitrate")?.let { it / 1000 },
            doviProfile = doviProfile(range, video?.intOrNull("DvProfile")),
            doviBlCompatId = video?.intOrNull("DvBlSignalCompatibilityId"),
            doviElPresent = video?.flagOrNull("ElPresentFlag"),
            doviRpuPresent = video?.flagOrNull("RpuPresentFlag"),
            videoColorTrc = when {
                range.contains("HDR10", ignoreCase = true) -> "smpte2084"
                range.contains("HLG", ignoreCase = true) -> "arib-std-b67"
                else -> video?.str("ColorTransfer")
            },
            videoBitDepth = video?.intOrNull("BitDepth"),
            markers = segments?.let { markers(it, duration) }?.takeIf { it.isNotEmpty() } ?: chapterMarkers(o, duration),
            streams = streams.mapNotNull { stream(it, base.ratingKey, sourceId, defaultAudio?.intOrNull("Index"), dialect) },
            chapters = chapters(o, duration),
            hasPreviewThumbs = false,
            partSize = source?.longOrNull("Size"),
            audioChannels = defaultAudio?.intOrNull("Channels")
        )
    }

    /**
     * An audio or subtitle stream as a [PlexStream]: `id` = Jellyfin's `Index` (what PlaybackInfo's
     * AudioStreamIndex / SubtitleStreamIndex take); `streamIndex` the same for tracks inside the file and
     * null for external files, so the direct-play track matcher counts file tracks in order; text
     * subtitles get Jellyfin's subtitle URL as `key` (it converts embedded text subtitles too).
     */
    fun stream(
        s: JSONObject,
        itemId: String,
        sourceId: String,
        defaultAudioIndex: Int? = null,
        dialect: MbDialect = MbDialect.JELLYFIN
    ): PlexStream? {
        val index = s.intOrNull("Index") ?: return null
        val type = when (s.str("Type")) {
            "Audio" -> PlexStream.AUDIO
            "Subtitle" -> PlexStream.SUBTITLE
            else -> return null
        }
        val codec = s.str("Codec")?.lowercase(Locale.ROOT)
        val external = s.optBoolean("IsExternal", false)
        val text = type == PlexStream.SUBTITLE && s.optBoolean("IsTextSubtitleStream", false)
        val key = if (text) subtitlePath(itemId, sourceId, index, codec, dialect) else null
        return PlexStream(
            id = index.toString(),
            streamType = type,
            language = languageName(s.str("Language")),
            languageCode = s.str("Language")?.takeUnless { it.equals("und", ignoreCase = true) },
            title = s.str("DisplayTitle") ?: s.str("Title"),
            codec = codec,
            selected = type == PlexStream.AUDIO && index == defaultAudioIndex,
            isDefault = s.optBoolean("IsDefault", false),
            forced = s.optBoolean("IsForced", false),
            channels = s.intOrNull("Channels"),
            key = key,
            streamIndex = if (external) null else index,
            atmos = type == PlexStream.AUDIO && isAtmos(s)
        )
    }

    /** Atmos as Jellyfin words it ("Dolby TrueHD + Dolby Atmos" in `Profile`, or the display title). */
    fun isAtmos(s: JSONObject): Boolean = AudioLabels.isAtmos(s.str("DisplayTitle"), s.str("Title"), s.str("Profile"))

    /**
     * The Dolby Vision profile: Jellyfin's `DvProfile` when it reports one, else read from `VideoRangeType`
     * (10.11): DOVIWithEL / DOVIWithELHDR10Plus are dual-layer Profile 7, DOVI is Profile 5 (no base layer),
     * DOVIWithHDR10 / HLG / SDR / HDR10Plus are Profile 8.x.
     * ✅ Assumption: DOVIInvalid (Jellyfin found a DV record it doesn't trust) and any DOVI* name this list
     * doesn't know are not reliably Dolby Vision, so null: the picture then counts as HDR10/HLG/SDR from the
     * transfer, and nothing DV-specific (the P5/P7 rules) acts on a guess.
     */
    fun doviProfile(range: String?, dvProfile: Int?): Int? {
        if (dvProfile != null) return dvProfile
        return when (range?.uppercase(Locale.ROOT)) {
            "DOVIWITHEL", "DOVIWITHELHDR10PLUS" -> 7
            "DOVI" -> 5
            "DOVIWITHHDR10", "DOVIWITHHLG", "DOVIWITHSDR", "DOVIWITHHDR10PLUS" -> 8
            else -> null
        }
    }

    /** Jellyfin serves any text subtitle as srt or vtt (converting embedded ones). */
    fun subtitlePath(itemId: String, sourceId: String, index: Int, codec: String?, dialect: MbDialect = MbDialect.JELLYFIN): String {
        val ext = if (codec == "vtt" || codec == "webvtt") "vtt" else "srt"
        return dialect.subtitlePath(itemId, sourceId, index, ext)
    }

    /**
     * Emby's range as a Jellyfin VideoRangeType, so one reading serves both: `ExtendedVideoSubType`
     * "DoviProfile76" / "DoviProfile81" / "DoviProfile50" → DOVIWithEL / DOVIWithHDR10 / DOVI;
     * "Hdr10" / "Hdr10Plus" / "Hlg" (or a `VideoRange` naming HDR 10 / HLG) → HDR10 / HDR10Plus / HLG.
     */
    fun embyRangeType(video: JSONObject): String? {
        val sub = video.str("ExtendedVideoSubType")?.lowercase(Locale.ROOT).orEmpty()
        val range = video.str("VideoRange")?.lowercase(Locale.ROOT).orEmpty()
        Regex("doviprofile(\\d)(\\d)?").find(sub)?.let { m ->
            return when (m.groupValues[1]) {
                "7" -> "DOVIWithEL"
                "5" -> "DOVI"
                "8" -> when (m.groupValues[2]) { "4" -> "DOVIWithHLG"; "2" -> "DOVIWithSDR"; else -> "DOVIWithHDR10" }
                else -> null
            }
        }
        return when {
            "hdr10plus" in sub || "hdr10+" in range -> "HDR10Plus"
            "hdr10" in sub || "hdr 10" in range || "hdr10" in range -> "HDR10"
            "hlg" in sub || "hlg" in range -> "HLG"
            range == "sdr" || sub == "none" -> "SDR"
            else -> null
        }
    }

    /**
     * Emby (4.8+) marks intro and credits as chapters: `MarkerType` IntroStart … IntroEnd → intro,
     * CreditsStart → credits up to the end (always `final`). Ordinary chapters are ignored.
     */
    fun chapterMarkers(o: JSONObject, durationMs: Long?): List<PlexMarker> {
        val arr = o.optJSONArray("Chapters") ?: return emptyList()
        val marks = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.mapNotNull { c ->
            val type = c.str("MarkerType") ?: return@mapNotNull null
            JellyfinTicks.toMs(c.longOrNull("StartPositionTicks"))?.let { type to it }
        }.sortedBy { it.second }
        val out = mutableListOf<PlexMarker>()
        marks.filter { it.first == "IntroStart" }.forEach { (_, start) ->
            val end = marks.firstOrNull { it.first == "IntroEnd" && it.second > start }?.second ?: return@forEach
            out += PlexMarker(type = "intro", startMs = start, endMs = end, final = false)
        }
        marks.firstOrNull { it.first == "CreditsStart" }?.let { (_, start) ->
            val end = durationMs?.takeIf { it > start } ?: return@let
            out += PlexMarker(type = "credits", startMs = start, endMs = end, final = true)
        }
        return out.sortedBy { it.startMs }
    }

    /** `/MediaSegments/{id}` → Skip Intro / Skip Credits markers. Recap, preview and commercial are left out. */
    fun markers(reply: JSONObject, durationMs: Long?): List<PlexMarker> = array(reply).mapNotNull { seg ->
        val type = when (seg.str("Type")?.lowercase(Locale.ROOT)) {
            "intro" -> "intro"
            "outro" -> "credits"
            else -> return@mapNotNull null
        }
        val start = JellyfinTicks.toMs(seg.longOrNull("StartTicks")) ?: return@mapNotNull null
        val end = JellyfinTicks.toMs(seg.longOrNull("EndTicks")) ?: return@mapNotNull null
        if (end <= start) return@mapNotNull null
        // Credits that run (nearly) to the end, as opposed to a mid-show tag.
        val final = type == "credits" && durationMs != null && end >= durationMs - maxOf(10_000L, durationMs / 50)
        PlexMarker(type = type, startMs = start, endMs = end, final = final)
    }.sortedBy { it.startMs }

    fun chapters(o: JSONObject, durationMs: Long?): List<PlexChapter> {
        val arr = o.optJSONArray("Chapters") ?: return emptyList()
        val starts = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .mapNotNull { c -> JellyfinTicks.toMs(c.longOrNull("StartPositionTicks"))?.let { it to c.str("Name") } }
            .sortedBy { it.first }
        return starts.mapIndexed { i, (start, name) ->
            PlexChapter(index = i + 1, title = name, startMs = start, endMs = starts.getOrNull(i + 1)?.first ?: durationMs)
        }
    }

    // ------------------------------------------------------------------ helpers

    /** "4k" / "1080" / "720" / "sd", as Plex's videoResolution. */
    fun resolution(width: Int?, height: Int?): String? {
        val w = width ?: 0
        val h = height ?: 0
        if (w <= 0 && h <= 0) return null
        return when {
            w >= 3456 || h >= 1944 -> "4k"
            w >= 1728 || h >= 972 -> "1080"
            w >= 1152 || h >= 648 -> "720"
            else -> "sd"
        }
    }

    /** Dolby Vision / HDR10 / HLG from a video stream's VideoRangeType (10.9+), else null for SDR. */
    fun hdrFormat(video: JSONObject): String? {
        val range = video.str("VideoRangeType") ?: video.str("VideoRange") ?: return null
        return when {
            // Not trusted as DV (see doviProfile): HDR10 when the transfer says PQ, else nothing.
            range.equals("DOVIInvalid", ignoreCase = true) ->
                if (video.str("ColorTransfer").equals("smpte2084", ignoreCase = true)) "HDR10" else null
            range.startsWith("DOVI", ignoreCase = true) -> "Dolby Vision"
            range.startsWith("HDR10", ignoreCase = true) || range.equals("HDR", ignoreCase = true) -> "HDR10"
            range.equals("HLG", ignoreCase = true) -> "HLG"
            else -> null
        }
    }

    /** Jellyfin reports a probed container list ("mov,mp4,m4a,…") on items; the player wants one name. */
    fun container(raw: String?): String? {
        val first = raw?.split(',')?.map { it.trim().lowercase(Locale.ROOT) }?.filter { it.isNotEmpty() } ?: return null
        return when {
            "mp4" in first -> "mp4"
            "matroska" in first || "mkv" in first -> "mkv"
            "webm" in first -> "webm"
            else -> first.firstOrNull()
        }
    }

    /** "eng" → "English" (ISO 639-2/1 codes); the code itself when the JVM doesn't know it. */
    fun languageName(code: String?): String? {
        val c = code?.trim()?.takeIf { it.isNotEmpty() && !it.equals("und", ignoreCase = true) } ?: return null
        val name = runCatching { Locale.forLanguageTag(c).getDisplayLanguage(Locale.ENGLISH) }.getOrNull()
        return name?.takeIf { it.isNotBlank() && !it.equals(c, ignoreCase = true) } ?: c
    }

    private fun primary(o: JSONObject): String? =
        JellyfinImages.path(o.str("Id"), "Primary", o.optJSONObject("ImageTags")?.str("Primary"))
            ?: JellyfinImages.path(o.str("SeriesId"), "Primary", o.str("SeriesPrimaryImageTag"))

    private fun backdrop(o: JSONObject): String? =
        JellyfinImages.path(o.str("Id"), "Backdrop", o.optJSONArray("BackdropImageTags")?.optString(0))
            ?: JellyfinImages.path(o.str("ParentBackdropItemId"), "Backdrop", o.optJSONArray("ParentBackdropImageTags")?.optString(0))
            ?: JellyfinImages.path(o.str("Id"), "Thumb", o.optJSONObject("ImageTags")?.str("Thumb"))

    private fun firstSource(o: JSONObject): JSONObject? = o.optJSONArray("MediaSources")?.optJSONObject(0)

    private fun streamsOf(source: JSONObject): List<JSONObject> = source.optJSONArray("MediaStreams")?.let(::objects).orEmpty()

    private fun objects(arr: JSONArray): List<JSONObject> = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }

    private fun epochSeconds(iso: String): Long? = runCatching { Instant.parse(iso).epochSecond }.getOrNull()
}

internal fun JSONObject.str(name: String): String? =
    if (isNull(name)) null else optString(name, "").takeIf { it.isNotBlank() }

internal fun JSONObject.intOrNull(name: String): Int? =
    if (has(name) && !isNull(name)) (opt(name) as? Number)?.toInt() ?: optString(name).toIntOrNull() else null

/** A 0/1 or true/false field, null when absent. */
internal fun JSONObject.flagOrNull(name: String): Boolean? =
    if (has(name) && !isNull(name)) when (val v = opt(name)) {
        is Boolean -> v
        is Number -> v.toInt() != 0
        else -> v.toString().let { it == "1" || it.equals("true", ignoreCase = true) }
    } else null

internal fun JSONObject.longOrNull(name: String): Long? =
    if (has(name) && !isNull(name)) (opt(name) as? Number)?.toLong() ?: optString(name).toLongOrNull() else null

internal fun JSONObject.doubleOrNull(name: String): Double? =
    if (has(name) && !isNull(name)) (opt(name) as? Number)?.toDouble() ?: optString(name).toDoubleOrNull() else null
