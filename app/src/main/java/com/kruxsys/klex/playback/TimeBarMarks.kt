package com.kruxsys.klex.playback

/** Where the time bar is cut for chapters. Pure. */
object TimeBarMarks {
    data class Span(val left: Float, val right: Float)

    /**
     * The bar's pieces, 0..[width], with [gap] between chapters. ✅ A cut closer than [minPiece] to the last one or to
     * the end is left out, so a title with a chapter every minute still has a bar and not a dotted line.
     */
    fun pieces(width: Float, durationMs: Long, startsMs: List<Long>, gap: Float, minPiece: Float): List<Span> {
        if (width <= 0f) return emptyList()
        if (durationMs <= 0L) return listOf(Span(0f, width))
        val pieces = ArrayList<Span>(startsMs.size + 1)
        var left = 0f
        for (start in startsMs.sorted()) {
            if (start <= 0L || start >= durationMs) continue
            val cut = (width.toDouble() * start / durationMs).toFloat()
            if (cut - gap / 2 - left < minPiece || width - cut - gap / 2 < minPiece) continue
            pieces += Span(left, cut - gap / 2)
            left = cut + gap / 2
        }
        pieces += Span(left, width)
        return pieces
    }

    /** The part of [piece] between [from] and [to], or null when there is none. */
    fun part(piece: Span, from: Float, to: Float): Span? {
        val left = maxOf(piece.left, from)
        val right = minOf(piece.right, to)
        return if (right > left) Span(left, right) else null
    }
}
