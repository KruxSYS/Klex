package com.kruxsys.klex.ui.library

import com.kruxsys.klex.PlexApi.PlexPage
import kotlin.random.Random

/** The library's Random chip: which title to open. Free of Android, so it can be unit tested. */
object RandomPick {

    /** A random index below [total], never [last] again while there is another; null when there is nothing. */
    fun index(total: Int, last: Int?, random: Random = Random): Int? {
        if (total <= 0) return null
        if (total == 1 || last == null || last !in 0 until total) return random.nextInt(total)
        val i = random.nextInt(total - 1)
        return if (i >= last) i + 1 else i
    }

    /**
     * One random item and its index. [known] is how many the grid already counts (0: not loaded yet, so
     * the first request asks). [fetch] reads one item at an offset; when the library has shrunk since and
     * the offset is empty, its reply's total is used for one more try.
     */
    fun <T> pick(known: Int, last: Int?, random: Random = Random, fetch: (start: Int) -> PlexPage<T>): Pair<Int, T>? {
        var total = known
        if (total <= 0) total = fetch(0).totalSize
        repeat(2) {
            val i = index(total, last, random) ?: return null
            val page = fetch(i)
            page.items.firstOrNull()?.let { return i to it }
            total = page.totalSize
        }
        return null
    }
}
