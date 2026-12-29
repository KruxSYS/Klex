package com.kruxsys.klex.playback

/**
 * How far LEFT / RIGHT move the time bar. A press is a small, exact step; holding speeds up with the time held, not with
 * the number of repeats (remotes repeat at different rates), up to the whole film in [WHOLE_FILM_MS]. Pure.
 */
object ScrubSpeed {
    private const val PRESS_MS = 10_000L
    private const val WHOLE_FILM_MS = 8_000L

    /** A gap between two repeats counts for this much at most, so a hiccup never becomes a jump. */
    private const val MAX_GAP_MS = 200L

    /** One press: 10 s, less in something short. */
    fun pressMs(durationMs: Long): Long = (durationMs / 30).coerceIn(1_000L, PRESS_MS)

    /** One repeat of a key held for [heldMs], [sinceLastMs] after the one before. */
    fun holdMs(heldMs: Long, sinceLastMs: Long, durationMs: Long): Long {
        val perSecond = when {
            heldMs < 1_500L -> 60_000L
            heldMs < 3_000L -> 180_000L
            heldMs < 5_000L -> 420_000L
            else -> 900_000L
        }
        val fastest = (durationMs * 1000L / WHOLE_FILM_MS).coerceAtLeast(1_000L)
        return (perSecond.coerceAtMost(fastest) * sinceLastMs.coerceIn(0L, MAX_GAP_MS) / 1000L).coerceAtLeast(1L)
    }
}
