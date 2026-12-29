package com.kruxsys.klex.playback.touch

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import com.kruxsys.klex.R
import com.kruxsys.klex.playback.Fader
import com.kruxsys.klex.playback.KlexTimeBar
import com.kruxsys.klex.ui.common.formatClock

/**
 * TOUCH ONLY. What a gesture shows over the video: the side shade and "+30 s" label of a double-tap seek,
 * and the target time, distance and progress bar of a swipe scrub. Inflated into the player container,
 * under the prompts and the preview image; never clickable or focusable.
 */
@UnstableApi
class TouchSeekOverlay(container: ViewGroup, index: Int) {

    val root: View = LayoutInflater.from(container.context).inflate(R.layout.view_player_touch_overlay, container, false)
        .also { container.addView(it, index) }

    private val left: View = root.findViewById(R.id.touchSeekLeft)
    private val right: View = root.findViewById(R.id.touchSeekRight)
    private val leftLabel: TextView = root.findViewById(R.id.touchSeekLeftLabel)
    private val rightLabel: TextView = root.findViewById(R.id.touchSeekRightLabel)
    private val scrubPanel: View = root.findViewById(R.id.touchScrubPanel)
    private val scrubTarget: TextView = root.findViewById(R.id.touchScrubTarget)
    private val scrubDelta: TextView = root.findViewById(R.id.touchScrubDelta)

    /** The scrub's progress bar (the preview image is placed over it). */
    val scrubBar: View = root.findViewById(R.id.touchScrubBar)
    val scrubTimeBar: KlexTimeBar = root.findViewById<KlexTimeBar>(R.id.touchScrubTimeBar).apply { emphasised = true }

    private val fadeSides = Runnable {
        for (v in listOf(left, right)) {
            if (v.visibility == View.VISIBLE) {
                v.animate().alpha(0f).setDuration(Fader.OUT_MS).withEndAction { v.visibility = View.GONE }.start()
            }
        }
    }

    /** A double-tap seek: shade the tapped side and say how far the run has gone ("+1:00"). */
    fun showSeek(forward: Boolean, label: String) {
        val (side, other, text) = if (forward) Triple(right, left, rightLabel) else Triple(left, right, leftLabel)
        other.animate().cancel()
        other.visibility = View.GONE
        // A third of the width: the zone a tap seeks in.
        val third = root.width / 3
        if (third > 0 && side.layoutParams.width != third) {
            side.layoutParams = side.layoutParams.apply { width = third }
        }
        text.text = label
        side.animate().cancel()
        side.alpha = 1f
        side.visibility = View.VISIBLE
        root.removeCallbacks(fadeSides)
        root.postDelayed(fadeSides, SEEK_VISIBLE_MS)
    }

    /** A swipe in progress: [targetMs] where it would land, [deltaMs] how far that is from where it began. */
    fun showScrub(targetMs: Long, deltaMs: Long, durationMs: Long, bufferedMs: Long, chapterStartsMs: List<Long>) {
        root.removeCallbacks(fadeSides)
        left.visibility = View.GONE
        right.visibility = View.GONE
        scrubTarget.text = formatClock(targetMs)
        scrubDelta.text = SeekLabels.delta(deltaMs)
        scrubTimeBar.chapterStartsMs = chapterStartsMs
        scrubTimeBar.setDuration(durationMs.coerceAtLeast(0L))
        scrubTimeBar.setPosition(targetMs)
        scrubTimeBar.setBufferedPosition(bufferedMs)
        scrubPanel.visibility = View.VISIBLE
        scrubBar.visibility = View.VISIBLE
    }

    fun hideScrub() {
        scrubPanel.visibility = View.GONE
        scrubBar.visibility = View.GONE
    }

    fun hideAll() {
        root.removeCallbacks(fadeSides)
        for (v in listOf(left, right)) {
            v.animate().cancel()
            v.visibility = View.GONE
        }
        hideScrub()
    }

    private companion object {
        const val SEEK_VISIBLE_MS = 700L
    }
}
