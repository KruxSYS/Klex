package com.example.plexsync.playback

/** Settings > Subtitle size: labels, Plex's burn-in size (the transcode's subtitleSize) and the player's text scale. */
object SubtitleSizes {
    val LABELS = listOf("Small", "Medium", "Large", "Extra large")

    // Medium is what was always sent (75) and the player's default text size.
    private val BURN_PERCENT = listOf(50, 75, 100, 125)
    private val TEXT_SCALE = listOf(0.8f, 1f, 1.25f, 1.5f)

    /** Media3's SubtitleView.DEFAULT_TEXT_SIZE_FRACTION, kept here so this stays testable off-device. */
    private const val DEFAULT_TEXT_SIZE_FRACTION = 0.0533f

    fun burnPercent(index: Int): Int = BURN_PERCENT[index.coerceIn(0, BURN_PERCENT.lastIndex)]

    fun textScale(index: Int): Float = TEXT_SCALE[index.coerceIn(0, TEXT_SCALE.lastIndex)]

    /**
     * Player-drawn subtitle text height in px for a player [viewHeightPx] tall. ✅ Taken from the
     * player, not the picture: Media3's SubtitleView sits inside the video's aspect-ratio frame, so
     * a fractional size shrank on wide films and grew with Zoom/Fill. This is the same for every video.
     */
    fun textSizePx(index: Int, viewHeightPx: Int): Float =
        viewHeightPx.coerceAtLeast(0) * DEFAULT_TEXT_SIZE_FRACTION * textScale(index)
}
