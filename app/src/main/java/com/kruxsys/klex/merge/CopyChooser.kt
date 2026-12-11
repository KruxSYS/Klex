package com.kruxsys.klex.merge

import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.sources.Source

/** What a copy is like, from its server's details: for the best-quality pick and the "Available on" lines. */
data class CopyQuality(
    /** Plex-style videoResolution: "4k", "1080", "720", "480", "sd". */
    val resolution: String? = null,
    /** "Dolby Vision", "HDR10", "HLG", or null for SDR. */
    val hdr: String? = null,
    val audioChannels: Int? = null,
    val atmos: Boolean = false,
    val bitrateKbps: Int? = null
)

/**
 * Which copy of a title plays by default (Settings › Preferred source). Pure.
 *
 * The first copy whose source is in the preferred list (in its order); otherwise the best quality —
 * resolution, then Dolby Vision > HDR10 > HLG > SDR, then audio channels, Atmos, bitrate — with ties (and
 * copies whose quality isn't known yet) going to the earlier source in the user's source order.
 */
object CopyChooser {

    /** A copy's source: Jellyfin/Emby servers are their own source (`jf:` / `emby:`); any other server is Plex's. */
    fun sourceIdOf(serverId: String?): String =
        if (serverId != null && (serverId.startsWith("jf:") || serverId.startsWith("emby:"))) serverId else Source.PLEX_ID

    fun choose(
        copies: List<PlexItem>,
        preferred: List<String>,
        sourceOrder: List<String>,
        quality: (PlexItem) -> CopyQuality? = { null }
    ): PlexItem {
        require(copies.isNotEmpty())
        for (p in preferred) copies.firstOrNull { sourceIdOf(it.serverId) == p }?.let { return it }
        fun orderOf(c: PlexItem) = sourceOrder.indexOf(sourceIdOf(c.serverId)).let { if (it < 0) Int.MAX_VALUE else it }
        return copies.withIndex().sortedWith(
            compareByDescending<IndexedValue<PlexItem>> { score(quality(it.value)) }
                .thenBy { orderOf(it.value) }
                .thenBy { it.index }
        ).first().value
    }

    /** Higher is better; unknown quality is lowest. */
    fun score(q: CopyQuality?): Long {
        if (q == null) return -1
        val res = when (q.resolution?.lowercase()) {
            "4k", "2160" -> 5
            "1080" -> 4
            "720" -> 3
            "576", "480" -> 2
            "sd" -> 1
            else -> 0
        }
        val hdr = when {
            q.hdr == null -> 0
            q.hdr.contains("vision", ignoreCase = true) -> 3
            q.hdr.contains("hdr10", ignoreCase = true) -> 2
            q.hdr.contains("hlg", ignoreCase = true) -> 1
            else -> 0
        }
        val ch = (q.audioChannels ?: 0).coerceIn(0, 16)
        val atmos = if (q.atmos) 1 else 0
        val br = (q.bitrateKbps ?: 0).coerceIn(0, 999_999)
        return (((res * 4L + hdr) * 17L + ch) * 2L + atmos) * 1_000_000L + br
    }
}

/** The "Available on" panel's line for one copy (Details, merged titles). Pure. */
object CopyLines {
    /** "4K Dolby Vision · TrueHD Atmos 7.1" for a movie, "3 Seasons" for a show; null when nothing is known. */
    fun version(
        isShow: Boolean,
        seasons: Int?,
        resolutionBadge: String?,
        audioBadge: String?
    ): String? {
        val parts = if (isShow) listOfNotNull(seasons?.let { if (it == 1) "1 Season" else "$it Seasons" })
        else listOfNotNull(resolutionBadge, audioBadge)
        return parts.filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null }
    }

    /** What a copy is like, from its details' fields, for [CopyChooser]. */
    fun quality(resolution: String?, hdr: String?, channels: Int?, atmos: Boolean) = CopyQuality(resolution, hdr, channels, atmos)
}
