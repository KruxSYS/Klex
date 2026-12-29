package com.kruxsys.klex.playback

import com.kruxsys.klex.ui.common.formatClock

/** What the Skip and Up Next prompts say. Pure. */
object PromptText {
    enum class Skip(val offer: String, val counting: String) {
        INTRO("Skip Intro", "Skipping intro"),
        CREDITS("Skip Credits", "Skipping credits"),
        /** The final credits, with an episode to go on to. */
        NEXT("Skip Credits", "Next episode")
    }

    /** "Skipping intro in 5 s". */
    fun counting(what: Skip, seconds: Long): String = "${what.counting} in ${time(seconds)}"

    /** "Up next in 3:57". ✅ It counted plain seconds: "Up next in 237s". */
    fun upNext(seconds: Long): String = "Up next in ${time(seconds)}"

    private fun time(seconds: Long): String = if (seconds < 60) "${seconds.coerceAtLeast(0)} s" else formatClock(seconds * 1000)

    /**
     * Which keys act on a prompt. ✅ Only on a TV, and OK only while the controls are down: with them up it presses the
     * button that has the focus. BACK stops a countdown either way. Null = no hint.
     */
    fun skipHint(isTouch: Boolean, controlsUp: Boolean, counting: Boolean): String? = when {
        isTouch -> null
        counting -> "BACK to cancel"
        controlsUp -> null
        else -> "OK"
    }

    fun upNextHint(isTouch: Boolean, controlsUp: Boolean, counting: Boolean): String? = when {
        isTouch -> "Tap to play now"
        controlsUp -> if (counting) "BACK to cancel" else null
        counting -> "OK to play now · BACK to cancel"
        else -> "OK to play now · BACK to dismiss"
    }

    /** How much of a wait is over, in thousandths. */
    fun elapsed(leftMs: Long, totalMs: Long): Int =
        if (totalMs <= 0L) 1000 else (1000 - leftMs.coerceIn(0L, totalMs) * 1000 / totalMs).toInt()
}
