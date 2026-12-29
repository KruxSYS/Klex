package com.kruxsys.klex.playback

import android.widget.TextView
import com.kruxsys.klex.ui.common.formatClock
import kotlin.math.ceil

/** The times on either side of a time bar. */
object PlayerTimes {
    /** "-1:39:50"; nothing while the length isn't known. Whole seconds, so it ticks with the elapsed time and the two add up. Pure. */
    fun remaining(positionMs: Long, durationMs: Long): String =
        if (durationMs > 0L) "-" + formatClock((durationMs / 1000 - positionMs / 1000).coerceAtLeast(0L) * 1000) else ""

    /** ✅ Both keep the width their longest time needs, or the bar between them would jump when a scrub passes 10:00. */
    fun set(elapsed: TextView, left: TextView, positionMs: Long, durationMs: Long) {
        elapsed.text = formatClock(positionMs)
        left.text = remaining(positionMs, durationMs)
        elapsed.keepWidth(formatClock(durationMs.coerceAtLeast(0L)))
        left.keepWidth(remaining(0L, durationMs))
    }

    private fun TextView.keepWidth(longest: String) {
        if (tag == longest) return
        tag = longest
        minWidth = ceil(paint.measureText(longest)).toInt()
    }
}
