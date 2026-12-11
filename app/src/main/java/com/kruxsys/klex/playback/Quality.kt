package com.kruxsys.klex.playback

import java.util.Locale

/**
 * A transcode quality: `videoResolution` + `maxVideoBitrate` (kbps) on the transcode URL.
 * Mirrors webui config.js QUALITY_TIERS / QUALITY_PRESETS, with the same ids.
 */
data class QualityOption(
    val id: String,
    val label: String,
    val note: String? = null,
    val height: Int? = null,
    val videoResolution: String? = null,
    val maxVideoBitrateKbps: Int? = null
)

object Qualities {
    const val ORIGINAL = "original"
    const val AUTO = "auto"

    /**
     * The short list shown first. "Original" and "Auto" send no limit (webui: params null / {}), and
     * both direct play when the device can. The 4K tier is Android-only (webui has 4K in the grid only).
     */
    val tiers = listOf(
        QualityOption(ORIGINAL, "Original", "Direct play when possible"),
        QualityOption(AUTO, "Auto", "Plex decides"),
        QualityOption("t_2160", "4K", "40 Mbps", 2160, "3840x2160", 40000),
        QualityOption("t_1080", "1080p", "20 Mbps", 1080, "1920x1080", 20000),
        QualityOption("t_720", "720p", "8 Mbps", 720, "1280x720", 8000),
        QualityOption("t_480", "480p", "3 Mbps", 480, "854x480", 3000)
    )

    /** The full grid behind "More qualities". */
    val presets = listOf(
        preset("80m_4k", 2160, "3840x2160", 80000),
        preset("60m_4k", 2160, "3840x2160", 60000),
        preset("40m_4k", 2160, "3840x2160", 40000),
        preset("30m_4k", 2160, "3840x2160", 30000),
        preset("20m_4k", 2160, "3840x2160", 20000),
        preset("15m_4k", 2160, "3840x2160", 15000),

        preset("30m_1440", 1440, "2560x1440", 30000),
        preset("20m_1440", 1440, "2560x1440", 20000),
        preset("12m_1440", 1440, "2560x1440", 12000),
        preset("8m_1440", 1440, "2560x1440", 8000),

        preset("30m_1080", 1080, "1920x1080", 30000),
        preset("20m_1080", 1080, "1920x1080", 20000),
        preset("15m_1080", 1080, "1920x1080", 15000),
        preset("12m_1080", 1080, "1920x1080", 12000),
        preset("10m_1080", 1080, "1920x1080", 10000),
        preset("8m_1080", 1080, "1920x1080", 8000),
        preset("6m_1080", 1080, "1920x1080", 6000),
        preset("4m_1080", 1080, "1920x1080", 4000),

        preset("10m_720", 720, "1280x720", 10000),
        preset("8m_720", 720, "1280x720", 8000),
        preset("6m_720", 720, "1280x720", 6000),
        preset("4m_720", 720, "1280x720", 4000),
        preset("3m_720", 720, "1280x720", 3000),
        preset("2m_720", 720, "1280x720", 2000),

        preset("4m_480", 480, "854x480", 4000),
        preset("3m_480", 480, "854x480", 3000),
        preset("2m_480", 480, "854x480", 2000),
        preset("1500_480", 480, "854x480", 1500),

        preset("2m_360", 360, "640x360", 2000),
        preset("1500_360", 360, "640x360", 1500),
        preset("1200_360", 360, "640x360", 1200),
        preset("800_360", 360, "640x360", 800),

        preset("900_240", 240, "426x240", 900),
        preset("500_240", 240, "426x240", 500)
    )

    /** A tier's note as shown: Auto names the server that decides (it said "Plex" with Jellyfin too). */
    fun noteFor(quality: QualityOption, jellyfin: Boolean): String? =
        if (jellyfin && quality.id == AUTO) "Jellyfin decides" else quality.note

    /** Auto's note naming who decides: [product] "Plex" / "Jellyfin" / "Emby", or null for "The server". */
    fun noteFor(quality: QualityOption, product: String?): String? =
        if (quality.id == AUTO && product != "Plex") "${product ?: "The server"} decides" else quality.note

    fun byId(id: String?): QualityOption =
        tiers.firstOrNull { it.id == id } ?: presets.firstOrNull { it.id == id } ?: tiers.first { it.id == AUTO }

    /** No resolution or bitrate limit: the file itself can be played. */
    fun allowsDirectPlay(quality: QualityOption): Boolean =
        quality.videoResolution == null && quality.maxVideoBitrateKbps == null

    /**
     * [chosen] held under [cap], for mobile data. A ceiling rather than a replacement: an explicit
     * choice already at or below the cap is respected, and only Original/Auto (which carry no limit
     * at all, and would direct play the source file) or something higher gets pulled down.
     */
    fun capped(chosen: QualityOption, cap: QualityOption): QualityOption {
        if (allowsDirectPlay(chosen)) return cap
        val overHeight = (chosen.height ?: 0) > (cap.height ?: 0)
        val overBitrate = (chosen.maxVideoBitrateKbps ?: 0) > (cap.maxVideoBitrateKbps ?: 0)
        return if (overHeight || overBitrate) cap else chosen
    }

    /** Plex won't upscale, so nothing above the source is offered (webui renderQuality). */
    fun fitsSource(quality: QualityOption, sourceTier: Int?): Boolean =
        quality.height == null || sourceTier == null || quality.height <= sourceTier

    private val STANDARD_SIZES = listOf(2160 to 3840, 1440 to 2560, 1080 to 1920, 720 to 1280, 480 to 854, 360 to 640, 240 to 426)

    /**
     * The resolution class of a file, by width as well as height. ✅ A widescreen 4K film is about
     * 3840x1600: going by its height alone hid every 4K option (and 1080p ones for 1920x800 files).
     */
    fun sourceTier(width: Int?, height: Int?): Int? {
        val byWidth = width?.let { w -> STANDARD_SIZES.firstOrNull { w >= it.second * 0.9 }?.first }
        val byHeight = height?.let { h -> STANDARD_SIZES.firstOrNull { h >= it.first * 0.9 }?.first }
        return listOfNotNull(byWidth, byHeight).maxOrNull() ?: height
    }

    fun resolutionLabel(height: Int?): String? = height?.let { if (it >= 2160) "4K" else "${it}p" }

    fun bitrateLabel(kbps: Int?): String? = kbps?.let {
        // Locale.ROOT, or a comma locale's "20,0 Mbps" slipped past the ".0" cleanup.
        if (it >= 1000) String.format(Locale.ROOT, "%.1f Mbps", it / 1000.0).replace(".0 ", " ") else "$it kbps"
    }

    private fun preset(id: String, height: Int, resolution: String, kbps: Int) = QualityOption(
        id = id,
        label = "${resolutionLabel(height)} • ${bitrateLabel(kbps)}",
        height = height,
        videoResolution = resolution,
        maxVideoBitrateKbps = kbps
    )
}
