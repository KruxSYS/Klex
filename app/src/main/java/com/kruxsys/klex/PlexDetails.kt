package com.kruxsys.klex

import com.kruxsys.klex.playback.AudioLabels
import org.w3c.dom.Element

/** A cast or crew member (`<Role>`, `<Director>`, `<Writer>`). [id] is the tag id used by `?actor=`. */
data class PlexPerson(
    val id: String?,
    val name: String,
    val role: String?,   // the character, for cast
    val thumb: String?   // absolute URL (metadata-static.plex.tv) or a server path
)

/** One rating source: [image] is Plex's source URI (e.g. `rottentomatoes://image.rating.ripe`), [type] critic/audience. */
data class PlexRating(val image: String?, val value: Double, val type: String)

/** An extra (trailer, behind the scenes, scene...). [partKey] tells local files from Plex's online ones. */
data class PlexExtra(
    val item: PlexItem,
    val extraType: Int?,
    val subtype: String?,
    val partKey: String?
) {
    val isTrailer: Boolean get() = extraType == 1 || subtype.equals("trailer", ignoreCase = true)

    /** Plex Pass online extras (`/services/iva/...`) rather than files in the library. */
    val isOnline: Boolean get() = partKey?.startsWith("/services/") == true
}

/** Everything the Details page shows about a movie or show (`/library/metadata/{key}`). */
data class PlexDetails(
    val ratingKey: String,
    val type: String,
    val title: String,
    val year: Int? = null,
    val originallyAvailableAt: String? = null,
    val durationMs: Long? = null,
    val contentRating: String? = null,
    val studio: String? = null,            // a show's network
    val tagline: String? = null,
    val summary: String? = null,
    val thumb: String? = null,
    val art: String? = null,
    val librarySectionId: String? = null,
    val ratings: List<PlexRating> = emptyList(),
    val userRating: Double? = null,        // 0..10
    val viewCount: Int = 0,
    val viewOffsetMs: Long = 0L,
    val leafCount: Int? = null,            // show: episodes
    val viewedLeafCount: Int? = null,
    val childCount: Int? = null,           // show: seasons
    val genres: List<String> = emptyList(),
    val directors: List<PlexPerson> = emptyList(),
    val writers: List<PlexPerson> = emptyList(),
    val roles: List<PlexPerson> = emptyList(),
    val videoResolution: String? = null,   // "4k", "1080", "sd"
    val hdrFormat: String? = null,         // "Dolby Vision" / "HDR10" / "HLG"
    val audioCodec: String? = null,        // of the default audio stream
    val audioChannels: Int? = null,
    val audioAtmos: Boolean = false,       // the default audio stream is Dolby Atmos (server text, AudioLabels.isAtmos)
    val audioLanguages: List<String> = emptyList(),
    val subtitleLanguages: List<String> = emptyList(),
    /** Present only when asked for with includeExtras / includeRelated. */
    val extras: List<PlexExtra> = emptyList(),
    val related: List<PlexHub> = emptyList()
) {
    val isShow: Boolean get() = type == "show"

    val isWatched: Boolean
        get() = if (leafCount != null && leafCount > 0) {
            viewedLeafCount != null && viewedLeafCount >= leafCount
        } else {
            viewCount > 0 && viewOffsetMs <= 0L
        }
}

/** Pure parsing of the Details responses, kept off PlexApi so it can be tested with fixtures. */
object PlexDetailsParser {
    /** People kept per list: a long-running show lists close to a thousand. */
    const val MAX_PEOPLE = 30
    /** Items kept per related row. */
    const val MAX_HUB_ITEMS = 20

    private val ITEM_TAGS = setOf("Video", "Directory")

    /** The item in a `/library/metadata/{key}` reply. */
    fun parseDetails(root: Element): PlexDetails? {
        val item = children(root).firstOrNull { it.tagName in ITEM_TAGS } ?: return null
        val ratingKey = item.attr("ratingKey") ?: return null

        val media = children(item, "Media").firstOrNull()
        val streams = media?.let { children(it, "Part").firstOrNull() }?.let { children(it, "Stream") }.orEmpty()
        val video = streams.firstOrNull { it.attrInt("streamType") == 1 }
        val audio = streams.filter { it.attrInt("streamType") == 2 }
        val defaultAudio = audio.firstOrNull { it.attrBool("selected") } ?: audio.firstOrNull { it.attrBool("default") } ?: audio.firstOrNull()

        val hdr = when {
            video?.attrInt("DOVIProfile") != null -> "Dolby Vision"
            video?.attr("colorTrc").equals("smpte2084", ignoreCase = true) -> "HDR10"
            video?.attr("colorTrc").equals("arib-std-b67", ignoreCase = true) -> "HLG"
            else -> null
        }

        return PlexDetails(
            ratingKey = ratingKey,
            type = item.attr("type") ?: item.tagName.lowercase(),
            title = item.attr("title") ?: "(untitled)",
            year = item.attrInt("year"),
            originallyAvailableAt = item.attr("originallyAvailableAt"),
            durationMs = item.attrLong("duration"),
            contentRating = item.attr("contentRating"),
            studio = item.attr("studio") ?: item.attr("network"),
            tagline = item.attr("tagline"),
            summary = item.attr("summary"),
            thumb = item.attr("thumb"),
            art = item.attr("art"),
            librarySectionId = item.attr("librarySectionID") ?: root.attr("librarySectionID"),
            ratings = parseRatings(item),
            userRating = item.attrDouble("userRating"),
            viewCount = item.attrInt("viewCount") ?: 0,
            viewOffsetMs = item.attrLong("viewOffset") ?: 0L,
            leafCount = item.attrInt("leafCount"),
            viewedLeafCount = item.attrInt("viewedLeafCount"),
            childCount = item.attrInt("childCount"),
            genres = children(item, "Genre").mapNotNull { it.attr("tag") },
            directors = people(item, "Director"),
            writers = people(item, "Writer"),
            roles = people(item, "Role"),
            videoResolution = media?.attr("videoResolution"),
            hdrFormat = hdr,
            audioCodec = defaultAudio?.attr("codec") ?: media?.attr("audioCodec"),
            audioChannels = defaultAudio?.attrInt("channels") ?: media?.attrInt("audioChannels"),
            audioAtmos = defaultAudio?.let {
                AudioLabels.isAtmos(it.attr("title"), it.attr("displayTitle"), it.attr("extendedDisplayTitle"), it.attr("profile"))
            } == true,
            audioLanguages = languages(audio),
            subtitleLanguages = languages(streams.filter { it.attrInt("streamType") == 3 }),
            extras = children(item, "Extras").firstOrNull()?.let(::parseExtras).orEmpty(),
            related = children(item, "Related").firstOrNull()?.let(::parseHubs).orEmpty()
        )
    }

    /**
     * Ratings from the `<Rating>` children when there are any, else the `rating`/`audienceRating`
     * attributes. One per source and type; a source without a value is dropped.
     */
    fun parseRatings(item: Element): List<PlexRating> {
        val out = ArrayList<PlexRating>()
        for (r in children(item, "Rating")) {
            val value = r.attrDouble("value") ?: continue
            out += PlexRating(r.attr("image"), value, r.attr("type") ?: "audience")
        }
        if (out.isEmpty()) {
            item.attrDouble("rating")?.let { out += PlexRating(item.attr("ratingImage"), it, "critic") }
            item.attrDouble("audienceRating")?.let { out += PlexRating(item.attr("audienceRatingImage"), it, "audience") }
        }
        return out.distinctBy { ratingSource(it.image) to it.type }
    }

    /** "rottentomatoes", "imdb", "themoviedb", or "" when unknown. */
    fun ratingSource(image: String?): String = image?.substringBefore("://", "")?.lowercase().orEmpty()

    /** `/library/metadata/{key}/extras` (or the inline `<Extras>`), in server order. */
    fun parseExtras(parent: Element): List<PlexExtra> = children(parent).mapNotNull { v ->
        if (v.tagName !in ITEM_TAGS) return@mapNotNull null
        val item = parsePlexItem(v) ?: return@mapNotNull null
        val part = children(v, "Media").firstOrNull()?.let { children(it, "Part").firstOrNull() }
        PlexExtra(item, v.attrInt("extraType"), v.attr("subtype"), part?.attr("key"))
    }

    /** The hubs of `/related` (or the inline `<Related>`), in server order, capped per row. */
    fun parseHubs(parent: Element): List<PlexHub> = children(parent, "Hub").mapNotNull { h ->
        val items = plexChildItems(h).take(MAX_HUB_ITEMS)
        if (items.isEmpty()) return@mapNotNull null
        PlexHub(
            identifier = h.attr("hubIdentifier") ?: "",
            key = h.attr("key"),
            title = h.attr("title") ?: "",
            type = h.attr("type") ?: "",
            more = h.attrBool("more"),
            items = items
        )
    }

    /** A hub that Plex cut short (`more=1`) and is worth fetching in full from its key. */
    fun needsMore(hub: PlexHub): Boolean = hub.more && hub.key != null && hub.items.size < MAX_HUB_ITEMS

    /** [hub] with its full list (capped); the inline items when the full list came back empty. */
    fun withMore(hub: PlexHub, full: List<PlexItem>): PlexHub =
        if (full.isEmpty()) hub else hub.copy(items = full.distinctBy { it.ratingKey }.take(MAX_HUB_ITEMS), more = false)

    /** `/similar`: items directly in the container, as one row. */
    fun parseSimilar(root: Element, title: String = "More Like This"): PlexHub? {
        val items = plexChildItems(root).take(MAX_HUB_ITEMS)
        if (items.isEmpty()) return null
        return PlexHub(identifier = "similar", key = null, title = title, type = items.first().type, more = false, items = items)
    }

    private fun people(item: Element, tag: String): List<PlexPerson> =
        children(item, tag).asSequence().mapNotNull { p ->
            val name = p.attr("tag") ?: return@mapNotNull null
            PlexPerson(id = p.attr("id"), name = name, role = p.attr("role"), thumb = p.attr("thumb"))
        }.take(MAX_PEOPLE).toList()

    private fun languages(streams: List<Element>): List<String> =
        streams.mapNotNull { it.attr("language") ?: it.attr("languageTag") ?: it.attr("languageCode") }.distinct()

    /** Direct element children of [e], optionally only those named [tag]. */
    private fun children(e: Element, tag: String? = null): List<Element> {
        val nodes = e.childNodes
        val out = ArrayList<Element>()
        for (i in 0 until nodes.length) {
            val c = nodes.item(i) as? Element ?: continue
            if (tag == null || c.tagName == tag) out += c
        }
        return out
    }
}
