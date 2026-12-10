package com.kruxsys.klex

import com.kruxsys.klex.playback.AudioLabels
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

/**
 * `/library/metadata/{key}?includeMarkers=1&includeChapters=1` → [PlexPlaybackMeta]. Used for the live reply
 * ([PlexApi.fetchPlaybackMeta]) and for the copy a download keeps (`meta.xml`), so offline playback sees the
 * same streams, markers and chapters.
 */
object PlexPlaybackParser {

    /** Parses [xml] text (a stored reply). */
    fun parseXml(xml: String, ratingKey: String): PlexPlaybackMeta {
        val factory = DocumentBuilderFactory.newInstance().apply {
            // A stored file is only ever Plex's reply: no DTDs or entities (where the platform parser supports saying so).
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            isExpandEntityReferences = false
        }
        val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)))
        return parse(doc.documentElement, ratingKey)
    }

    fun parse(root: Element, ratingKey: String): PlexPlaybackMeta {

        fun firstElement(tag: String): Element? {
            val nodes = root.getElementsByTagName(tag)
            return if (nodes.length > 0) nodes.item(0) as? Element else null
        }

        val item = firstElement("Video")
            ?: firstElement("Directory")
            ?: firstElement("Track")
            ?: throw RuntimeException("No playable item for ratingKey=$ratingKey")

        val mediaEl = item.getElementsByTagName("Media").let { if (it.length > 0) it.item(0) as? Element else null }
        val partEl = mediaEl?.getElementsByTagName("Part")?.let { if (it.length > 0) it.item(0) as? Element else null }

        val isWatched = (item.attrInt("viewCount") ?: 0) > 0 || (item.attrLong("viewedAt") ?: 0L) > 0L

        val markerNodes = item.getElementsByTagName("Marker")
        val markers = (0 until markerNodes.length).mapNotNull { i ->
            val m = markerNodes.item(i) as? Element ?: return@mapNotNull null
            val startMs = m.attrLong("startTimeOffset") ?: return@mapNotNull null
            val endMs = m.attrLong("endTimeOffset") ?: return@mapNotNull null
            if (endMs <= startMs) return@mapNotNull null
            PlexMarker(type = (m.attr("type") ?: "").lowercase(), startMs = startMs, endMs = endMs, final = m.attrBool("final"))
        }

        val chapterNodes = item.getElementsByTagName("Chapter")
        val chapters = (0 until chapterNodes.length).mapNotNull { i ->
            val c = chapterNodes.item(i) as? Element ?: return@mapNotNull null
            val startMs = c.attrLong("startTimeOffset") ?: return@mapNotNull null
            PlexChapter(
                index = c.attrInt("index") ?: (i + 1),
                title = c.attr("tag")?.takeIf { it.isNotBlank() },
                startMs = startMs,
                endMs = c.attrLong("endTimeOffset")
            )
        }.sortedBy { it.startMs }

        val streamNodes = partEl?.getElementsByTagName("Stream")
        val videoStreamEl = (0 until (streamNodes?.length ?: 0))
            .mapNotNull { streamNodes?.item(it) as? Element }
            .firstOrNull { it.attrInt("streamType") == 1 }
        val streams = (0 until (streamNodes?.length ?: 0)).mapNotNull { i ->
            val s = streamNodes?.item(i) as? Element ?: return@mapNotNull null
            val type = s.attrInt("streamType") ?: return@mapNotNull null
            if (type != PlexStream.AUDIO && type != PlexStream.SUBTITLE) return@mapNotNull null
            val id = s.attr("id") ?: return@mapNotNull null
            PlexStream(
                id = id,
                streamType = type,
                language = s.attr("language") ?: s.attr("languageTag") ?: s.attr("languageCode"),
                languageCode = s.attr("languageCode") ?: s.attr("languageTag"),
                title = s.attr("displayTitle") ?: s.attr("extendedDisplayTitle") ?: s.attr("title"),
                codec = s.attr("codec")?.lowercase(),
                selected = s.attrBool("selected"),
                isDefault = s.attrBool("default"),
                forced = s.attrBool("forced"),
                channels = s.attrInt("channels"),
                key = s.attr("key"),
                streamIndex = s.attrInt("index"),
                atmos = type == PlexStream.AUDIO && AudioLabels.isAtmos(
                    s.attr("title"), s.attr("displayTitle"), s.attr("extendedDisplayTitle"), s.attr("profile")
                )
            )
        }

        return PlexPlaybackMeta(
            ratingKey = ratingKey,
            type = item.getAttribute("type"),
            title = item.attr("title") ?: "(untitled)",
            durationMs = item.attrLong("duration"),
            mediaContainer = mediaEl?.attr("container"),
            videoCodec = mediaEl?.attr("videoCodec"),
            audioCodec = mediaEl?.attr("audioCodec"),
            partKey = partEl?.attr("key"),
            partId = partEl?.attr("id"),
            viewOffsetMs = item.attrLong("viewOffset"),
            viewedBefore = isWatched,
            parentRatingKey = item.attr("parentRatingKey"),
            grandparentRatingKey = item.attr("grandparentRatingKey"),
            grandparentTitle = item.attr("grandparentTitle"),
            parentIndex = item.attrInt("parentIndex"),
            index = item.attrInt("index"),
            parentTitle = item.attr("parentTitle"),
            year = item.attrInt("year"),
            guid = item.attr("guid"),
            summary = item.attr("summary"),
            thumb = item.attr("thumb"),
            art = item.attr("art"),
            grandparentThumb = item.attr("grandparentThumb"),
            contentRating = item.attr("contentRating"),
            rating = item.attrDouble("rating") ?: item.attrDouble("audienceRating"),
            videoResolution = mediaEl?.attr("videoResolution"),
            sourceWidth = mediaEl?.attrInt("width"),
            sourceHeight = mediaEl?.attrInt("height"),
            sourceBitrateKbps = mediaEl?.attrInt("bitrate"),
            doviProfile = videoStreamEl?.attrInt("DOVIProfile"),
            doviBlCompatId = videoStreamEl?.attrInt("DOVIBLCompatID"),
            doviElPresent = videoStreamEl?.attr("DOVIELPresent")?.let { it == "1" || it.equals("true", ignoreCase = true) },
            doviRpuPresent = videoStreamEl?.attr("DOVIRPUPresent")?.let { it == "1" || it.equals("true", ignoreCase = true) },
            videoColorTrc = videoStreamEl?.attr("colorTrc"),
            videoBitDepth = videoStreamEl?.attrInt("bitDepth"),
            markers = markers,
            streams = streams,
            chapters = chapters,
            hasPreviewThumbs = partEl?.attr("indexes")?.split(',')?.contains("sd") == true,
            partSize = partEl?.attrLong("size"),
            audioChannels = mediaEl?.attrInt("audioChannels")
        )
    }
}
