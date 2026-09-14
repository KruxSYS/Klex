package com.example.plexsync.playback

import android.view.View
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar
import com.example.plexsync.R
import com.example.plexsync.ui.common.formatClock
import kotlin.math.abs

/**
 * The progress bar shown on its own while LEFT / RIGHT skip with the controls hidden: elapsed time, the
 * timeline, time left and how far the presses have moved in total. It fades out shortly after the last
 * skip and is never focusable, so nothing stays over the video.
 */
@UnstableApi
class SkipBarOverlay(private val root: View, private val player: Player) {

    private val position: TextView = root.findViewById(R.id.skipBarPosition)
    private val timeBar: DefaultTimeBar = root.findViewById(R.id.skipBarTimeBar)
    private val timeLeft: TextView = root.findViewById(R.id.skipBarTimeLeft)
    private val delta: TextView = root.findViewById(R.id.skipBarDelta)

    /** Movement since the bar appeared; presses in quick succession add up. */
    private var totalMs = 0L

    private val tick = object : Runnable {
        override fun run() {
            update()
            root.postDelayed(this, TICK_MS)
        }
    }

    private val fade = Runnable {
        root.animate().alpha(0f).setDuration(FADE_MS).withEndAction { hideNow() }.start()
    }

    /** A skip just moved playback by [movedMs] (negative = back). */
    fun onSkip(movedMs: Long) {
        if (root.visibility != View.VISIBLE) totalMs = 0L
        totalMs += movedMs
        delta.text = deltaLabel(totalMs)

        root.animate().cancel()
        root.alpha = 1f
        root.visibility = View.VISIBLE
        update()

        root.removeCallbacks(tick)
        root.postDelayed(tick, TICK_MS)
        root.removeCallbacks(fade)
        root.postDelayed(fade, VISIBLE_MS)
    }

    /** Gone at once, e.g. when the full controls come up. */
    fun hideNow() {
        root.removeCallbacks(tick)
        root.removeCallbacks(fade)
        root.animate().cancel()
        root.visibility = View.GONE
        root.alpha = 1f
        totalMs = 0L
    }

    private fun update() {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        timeBar.setDuration(duration)
        timeBar.setPosition(pos)
        timeBar.setBufferedPosition(player.bufferedPosition)
        position.text = formatClock(pos)
        timeLeft.text = if (duration > 0L) "-" + formatClock((duration - pos).coerceAtLeast(0L)) else ""
    }

    private fun deltaLabel(ms: Long): String {
        val sign = if (ms < 0L) "−" else "+"
        val seconds = abs(ms) / 1000L
        return if (seconds >= 60L) "%s%d:%02d".format(sign, seconds / 60L, seconds % 60L) else "$sign$seconds s"
    }

    private companion object {
        const val VISIBLE_MS = 1500L
        const val FADE_MS = 250L
        const val TICK_MS = 250L
    }
}
