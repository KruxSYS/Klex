package com.example.plexsync.playback

import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.media3.ui.PlayerView

/**
 * Night mode: a black layer over the picture only, so subtitles, controls and prompts stay bright.
 *
 * ✅ An overlay rather than screen brightness: a TV's picture leaves over HDMI, where window
 * brightness does nothing.
 */
object NightMode {
    const val MAX_PERCENT = 90

    /** 0 is Off, then 5 % steps. */
    val STEPS = (0..MAX_PERCENT step 5).toList()

    fun label(percent: Int): String = if (percent <= 0) "Off" else "$percent%"

    /**
     * Sets the darkness on [playerView]. The layer goes inside the content frame, straight above the
     * video surface: the subtitle view and the controller are drawn above the content frame, so
     * they're untouched.
     */
    fun apply(playerView: PlayerView, percent: Int) {
        val frame = playerView.findViewById<ViewGroup?>(androidx.media3.ui.R.id.exo_content_frame) ?: return
        // Tagged, not given an id: Media3 looks up and casts exo_* ids.
        var layer = frame.findViewWithTag<View?>(TAG)
        if (layer == null) {
            if (percent <= 0) return
            layer = View(playerView.context).apply {
                tag = TAG
                setBackgroundColor(Color.BLACK)
                isFocusable = false
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            frame.addView(layer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        layer.alpha = percent.coerceIn(0, MAX_PERCENT) / 100f
        layer.visibility = if (percent > 0) View.VISIBLE else View.GONE
    }

    private const val TAG = "nightModeLayer"
}
