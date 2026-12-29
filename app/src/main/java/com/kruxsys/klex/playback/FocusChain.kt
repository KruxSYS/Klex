package com.kruxsys.klex.playback

/** Which view LEFT and RIGHT reach from each of a row's views, round the ends too. Pure. */
object FocusChain {
    data class Neighbours(val left: Int, val right: Int)

    /** [ids]: the views on screen, in order. ✅ A hidden one has no place in it, or a press would do nothing. */
    fun of(ids: List<Int>): Map<Int, Neighbours> = ids.withIndex().associate { (i, id) ->
        id to Neighbours(left = ids[(i + ids.size - 1) % ids.size], right = ids[(i + 1) % ids.size])
    }
}
