package com.kruxsys.klex.playback.touch

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToLong

/** Which way a drag on the video is going, once it has moved far enough to tell. */
enum class DragAxis { UNDECIDED, HORIZONTAL, VERTICAL }

/** Swipe-to-scrub arithmetic (touch only, no Android types). */
object SwipeScrub {

    const val MIN_SPAN_MS = 60_000L
    const val MAX_SPAN_MS = 300_000L

    /**
     * Undecided until the finger is past [slopPx]; then horizontal only when it moves mostly sideways
     * (more than twice as far as up or down), so a sloppy vertical drag never scrubs.
     */
    fun axis(dx: Float, dy: Float, slopPx: Float): DragAxis = when {
        hypot(dx.toDouble(), dy.toDouble()) < slopPx -> DragAxis.UNDECIDED
        abs(dx) > 2f * abs(dy) -> DragAxis.HORIZONTAL
        else -> DragAxis.VERTICAL
    }

    /**
     * How far one full screen width moves: a tenth of the video, at least 1 min and at most 5 min.
     * ✅ A fixed span felt glacial on a film and wild on a short; the time bar is there for big jumps.
     */
    fun spanMs(durationMs: Long): Long =
        if (durationMs <= 0L) MIN_SPAN_MS else (durationMs / 10L).coerceIn(MIN_SPAN_MS, MAX_SPAN_MS)

    /** Where a drag of [dxPx] across a [widthPx]-wide video lands, from [startMs], kept inside the video. */
    fun targetMs(startMs: Long, dxPx: Float, widthPx: Float, durationMs: Long): Long {
        if (widthPx <= 0f) return startMs.coerceAtLeast(0L)
        val moved = (dxPx / widthPx * spanMs(durationMs)).roundToLong()
        val target = startMs + moved
        return if (durationMs > 0L) target.coerceIn(0L, durationMs) else target.coerceAtLeast(0L)
    }

    fun deltaMs(startMs: Long, targetMs: Long): Long = targetMs - startMs
}
