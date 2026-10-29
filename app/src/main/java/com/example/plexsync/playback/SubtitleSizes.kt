package com.example.plexsync.playback

import kotlin.math.roundToInt

/** Settings > Subtitle size: labels, Plex's burn-in size (the transcode's subtitleSize) and the player's text scale. */
object SubtitleSizes {
    val LABELS = listOf("Small", "Medium", "Large", "Extra large")

    // Medium is what was always sent (75) and the player's default text size.
    private val BURN_PERCENT = listOf(50, 75, 100, 125)
    private val TEXT_SCALE = listOf(0.8f, 1f, 1.25f, 1.5f)

    /** Media3's SubtitleView.DEFAULT_TEXT_SIZE_FRACTION, kept here so this stays testable off-device. */
    private const val DEFAULT_TEXT_SIZE_FRACTION = 0.0533f

    private const val WIDESCREEN = 16f / 9f
    private const val MAX_BURN_PERCENT = 200

    fun burnPercent(index: Int): Int = BURN_PERCENT[index.coerceIn(0, BURN_PERCENT.lastIndex)]

    /**
     * The burn-in size for a [width]x[height] video. ✅ Plex sizes burned subtitles against the encoded
     * frame's height, so on a film wider than 16:9 (1920x800, 3840x1600) they came out about a quarter
     * smaller on screen than on an episode. Wider frames get a proportionally larger size; 16:9 and
     * narrower (and unknown sizes) send exactly [burnPercent].
     */
    fun burnPercent(index: Int, width: Int?, height: Int?): Int {
        val base = burnPercent(index)
        if (width == null || height == null || width <= 0 || height <= 0) return base
        val widen = (width.toFloat() / height / WIDESCREEN).coerceAtLeast(1f)
        return (base * widen).roundToInt().coerceAtMost(MAX_BURN_PERCENT)
    }

    fun textScale(index: Int): Float = TEXT_SCALE[index.coerceIn(0, TEXT_SCALE.lastIndex)]

    /**
     * Player-drawn subtitle text height in px for a player [viewHeightPx] tall. ✅ Taken from the
     * player, not the picture: Media3's SubtitleView sits inside the video's aspect-ratio frame, so
     * a fractional size shrank on wide films and grew with Zoom/Fill. This is the same for every video.
     */
    fun textSizePx(index: Int, viewHeightPx: Int): Float =
        viewHeightPx.coerceAtLeast(0) * DEFAULT_TEXT_SIZE_FRACTION * textScale(index)
}
