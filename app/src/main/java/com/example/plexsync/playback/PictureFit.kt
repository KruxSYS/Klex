package com.example.plexsync.playback

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

/** Settings > Picture: how the video fills the screen. Night mode's layer sits in the same frame, so it follows. */
object PictureFit {
    val LABELS = listOf("Fit", "Zoom", "Stretch")
    val NOTES = listOf(
        "The whole picture, with black bars when the shapes differ",
        "Fills the screen, trimming the edges (wide films on a 16:9 TV)",
        "Fills the screen, squeezing the picture out of shape"
    )

    fun label(index: Int): String = LABELS[index.coerceIn(0, LABELS.lastIndex)]

    @OptIn(UnstableApi::class)
    fun apply(playerView: PlayerView, index: Int) {
        playerView.resizeMode = when (index) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
    }
}
