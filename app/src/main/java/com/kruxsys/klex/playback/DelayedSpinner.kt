package com.kruxsys.klex.playback

import android.os.SystemClock
import android.view.View

/**
 * When a spinner shows: only for a wait of [SHOW_AFTER_MS] or more, and then for at least [SHOWN_FOR_MS], so a brief
 * stall doesn't flicker. Pure; times are any steady clock in ms.
 */
class SpinnerTiming {
    private var waitingSince: Long? = null
    private var shownSince: Long? = null

    val isVisible: Boolean get() = shownSince != null

    /** [waiting] at [nowMs]. Returns how long until this has to be asked again, or null when nothing will change by itself. */
    fun update(waiting: Boolean, nowMs: Long): Long? {
        val shown = shownSince
        if (waiting) {
            val since = waitingSince ?: nowMs.also { waitingSince = it }
            if (shown != null) return null
            val left = since + SHOW_AFTER_MS - nowMs
            if (left > 0) return left
            shownSince = nowMs
            return null
        }
        waitingSince = null
        if (shown == null) return null
        val left = shown + SHOWN_FOR_MS - nowMs
        if (left > 0) return left
        shownSince = null
        return null
    }

    /** Gone at once: the screen it was on closed, or something else covers it. */
    fun reset() {
        waitingSince = null
        shownSince = null
    }

    companion object {
        const val SHOW_AFTER_MS = 500L
        const val SHOWN_FOR_MS = 500L
    }
}

/** [view] (a spinner) shown by [SpinnerTiming]. */
class DelayedSpinner(private val view: View) {
    private val timing = SpinnerTiming()
    private val again = Runnable { set(waiting) }

    private var waiting = false

    fun set(waiting: Boolean) {
        this.waiting = waiting
        view.removeCallbacks(again)
        val next = timing.update(waiting, SystemClock.uptimeMillis())
        view.visibility = if (timing.isVisible) View.VISIBLE else View.INVISIBLE
        if (next != null) view.postDelayed(again, next)
    }

    fun hideNow() {
        waiting = false
        view.removeCallbacks(again)
        timing.reset()
        view.visibility = View.INVISIBLE
    }
}
