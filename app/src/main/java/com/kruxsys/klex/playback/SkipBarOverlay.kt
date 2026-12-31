package com.kruxsys.klex.playback

import android.view.View
import android.widget.TextView
import androidx.core.view.isInvisible
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.kruxsys.klex.R
import com.kruxsys.klex.playback.touch.SeekLabels

/**
 * The progress bar shown on its own while LEFT / RIGHT skip with the controls hidden: elapsed time, the
 * timeline, time left and how far the presses have moved in total. It fades out shortly after the last
 * skip and is never focusable, so nothing stays over the video.
 */
@UnstableApi
class SkipBarOverlay(private val root: View, private val player: Player, private val onShownChanged: () -> Unit) {

    private val position: TextView = root.findViewById(R.id.skipBarPosition)
    private val timeBar: KlexTimeBar = root.findViewById<KlexTimeBar>(R.id.skipBarTimeBar).apply { emphasised = true }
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

    private val bar = Fader(root)
    private val fade = Runnable {
        bar.hide(then = ::reset)
        onShownChanged()
    }

    val isShown: Boolean get() = bar.isShown

    /** From the bottom of the player to the top of the time bar's row; the amount above it stands mid-screen. */
    val rowHeight: Int get() = root.height - (timeBar.parent as View).top

    init {
        // The first time it has no height until it is laid out.
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop && isShown) onShownChanged()
        }
    }

    /** A skip just moved playback by [movedMs] (negative = back); [showAmount] off when that is on screen already. */
    fun onSkip(movedMs: Long, chapterStartsMs: List<Long>, showAmount: Boolean) {
        timeBar.chapterStartsMs = chapterStartsMs
        if (!bar.isShown) totalMs = 0L
        totalMs += movedMs
        delta.text = SeekLabels.delta(totalMs)
        delta.isInvisible = !showAmount

        update()
        bar.show()
        onShownChanged()

        root.removeCallbacks(tick)
        root.postDelayed(tick, TICK_MS)
        root.removeCallbacks(fade)
        root.postDelayed(fade, VISIBLE_MS)
    }

    /** Gone at once, e.g. when the full controls come up. */
    fun hideNow() {
        val wasShown = isShown
        bar.hideNow()
        reset()
        if (wasShown) onShownChanged()
    }

    private fun reset() {
        root.removeCallbacks(tick)
        root.removeCallbacks(fade)
        totalMs = 0L
    }

    private fun update() {
        val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L } ?: 0L
        val pos = player.currentPosition.coerceAtLeast(0L)
        timeBar.setDuration(duration)
        timeBar.setPosition(pos)
        timeBar.setBufferedPosition(player.bufferedPosition)
        PlayerTimes.set(position, timeLeft, pos, duration)
    }

    private companion object {
        const val VISIBLE_MS = 1500L
        const val TICK_MS = 250L
    }
}
