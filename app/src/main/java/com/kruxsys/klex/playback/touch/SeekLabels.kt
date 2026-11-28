package com.kruxsys.klex.playback.touch

import kotlin.math.abs

/** The wording of a skip: "+30 s", "−1:30". Shared by the TV skip bar and the touch seek overlay. */
object SeekLabels {

    /**
     * How far playback moved, [ms] negative for back. ✅ Exactly what SkipBarOverlay showed before it moved
     * here (a unit test compares the two): the TV bar's text must not change.
     */
    fun delta(ms: Long): String {
        val sign = if (ms < 0L) "−" else "+"
        val seconds = abs(ms) / 1000L
        return if (seconds >= 60L) "%s%d:%02d".format(sign, seconds / 60L, seconds % 60L) else "$sign$seconds s"
    }

    /** The label after [count] taps of [stepSec] each: 3 × 30 forward = "+1:30". */
    fun accumulated(count: Int, stepSec: Int, forward: Boolean): String {
        val ms = count.toLong() * stepSec * 1000L
        return delta(if (forward) ms else -ms)
    }
}
