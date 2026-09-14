package com.example.plexsync.playback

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

    /** The short list shown first. "Original" and "Auto" send no limit (webui: params null / {}). */
    val tiers = listOf(
        QualityOption(ORIGINAL, "Original", "No quality limit"),
        QualityOption(AUTO, "Auto", "Plex decides"),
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

    fun byId(id: String?): QualityOption =
        tiers.firstOrNull { it.id == id } ?: presets.firstOrNull { it.id == id } ?: tiers.first { it.id == AUTO }

    /** Plex won't upscale, so nothing above the source is offered (webui renderQuality). */
    fun fitsSource(quality: QualityOption, sourceHeight: Int?): Boolean =
        quality.height == null || sourceHeight == null || quality.height <= sourceHeight

    fun resolutionLabel(height: Int?): String? = height?.let { if (it >= 2160) "4K" else "${it}p" }

    fun bitrateLabel(kbps: Int?): String? = kbps?.let {
        if (it >= 1000) "%.1f Mbps".format(it / 1000.0).replace(".0 ", " ") else "$it kbps"
    }

    private fun preset(id: String, height: Int, resolution: String, kbps: Int) = QualityOption(
        id = id,
        label = "${resolutionLabel(height)} • ${bitrateLabel(kbps)}",
        height = height,
        videoResolution = resolution,
        maxVideoBitrateKbps = kbps
    )
}
