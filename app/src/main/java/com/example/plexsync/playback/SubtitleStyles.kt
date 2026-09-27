package com.example.plexsync.playback

import android.graphics.Color
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView

/**
 * Settings > Subtitle style and colour, for subtitles the player draws (sidecar and embedded text).
 * Burned-in subtitles are part of the picture; Plex draws those in its own style.
 */
object SubtitleStyles {
    val LABELS = listOf("Device default", "Outline", "Shadow", "Box")
    val NOTES = listOf(
        "The device's caption settings",
        "Text with a dark outline",
        "Text with a soft drop shadow",
        "Text on a dark box"
    )

    val COLOR_LABELS = listOf("White", "Yellow")
    private val COLORS = intArrayOf(Color.WHITE, 0xFFFFE14D.toInt())

    fun label(index: Int): String = LABELS[index.coerceIn(0, LABELS.lastIndex)]

    fun colorLabel(index: Int): String = COLOR_LABELS[index.coerceIn(0, COLOR_LABELS.lastIndex)]

    @OptIn(UnstableApi::class)
    fun apply(view: SubtitleView, style: Int, color: Int) {
        if (style <= 0) {
            view.setApplyEmbeddedStyles(true)
            view.setUserDefaultStyle()
            return
        }
        val fg = COLORS[color.coerceIn(0, COLORS.lastIndex)]
        val none = Color.TRANSPARENT
        view.setStyle(
            when (style) {
                2 -> CaptionStyleCompat(fg, none, none, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK, null)
                3 -> CaptionStyleCompat(fg, 0xB3000000.toInt(), none, CaptionStyleCompat.EDGE_TYPE_NONE, none, null)
                else -> CaptionStyleCompat(fg, none, none, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, null)
            }
        )
        // A chosen style wins over colours and boxes set inside the subtitle file.
        view.setApplyEmbeddedStyles(false)
    }
}
