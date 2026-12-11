package com.kruxsys.klex.merge

import com.kruxsys.klex.LetterSearch
import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexItem
import java.util.Locale

/**
 * The merged Movies / TV Shows library's grid, worked out on the device from every source's titles
 * (2.7.0). Pure: sort, filter, the A–Z start and the hub rows over an already merged list.
 */
object MergedLibrary {
    /** Most titles one merged library holds (a page-by-page fetch of every source beyond that is too slow). */
    const val MAX_ITEMS = 20_000

    fun sortKey(item: PlexItem): String = (item.titleSort?.takeIf { it.isNotBlank() } ?: item.title).trim().lowercase(Locale.ROOT)

    /** The grid in the Sort chip's order, with the Unwatched / In progress chips applied (genre is fetched per source). */
    fun apply(items: List<PlexItem>, query: LibraryQuery): List<PlexItem> {
        val filtered = items.filter { item ->
            (!query.unwatched || !item.isWatched) && (!query.inProgress || isInProgress(item))
        }
        val byTitle = compareBy<PlexItem> { sortKey(it) }.thenBy { it.year ?: 0 }
        return when (query.sort) {
            LibraryQuery.SORT_ADDED -> filtered.sortedWith(compareByDescending<PlexItem> { it.addedAt ?: 0L }.then(byTitle))
            LibraryQuery.SORT_YEAR -> filtered.sortedWith(compareByDescending<PlexItem> { it.year ?: 0 }.then(byTitle))
            LibraryQuery.SORT_RATING -> filtered.sortedWith(compareByDescending<PlexItem> { it.rating ?: -1.0 }.then(byTitle))
            else -> filtered.sortedWith(byTitle)
        }
    }

    /** Partly watched: a movie with a resume point, a show with some but not all episodes seen. */
    fun isInProgress(item: PlexItem): Boolean {
        val leaves = item.leafCount
        if (leaves != null && leaves > 0) {
            val seen = item.viewedLeafCount ?: 0
            return seen in 1 until leaves
        }
        return item.viewOffsetMs > 0L && !item.isWatched
    }

    /** Where [letter] ("A".."Z", "#") starts in a title-sorted list: its first title at or after it. */
    fun letterStart(sorted: List<PlexItem>, letter: String): Int {
        val target = letter.trim().uppercase(Locale.ROOT).firstOrNull() ?: return 0
        if (target == '#') return 0
        val i = sorted.indexOfFirst { LetterSearch.letterOf(sortKey(it)) >= target }
        return if (i < 0) (sorted.size - 1).coerceAtLeast(0) else i
    }

    /** "Continue Watching" in this library: partly watched, last watched first. */
    fun continueWatching(items: List<PlexItem>, count: Int): List<PlexItem> =
        items.filter(::isInProgress).sortedByDescending { it.lastViewedAt ?: 0L }.take(count)

    /** Newest additions first. */
    fun recentlyAdded(items: List<PlexItem>, count: Int): List<PlexItem> =
        items.sortedByDescending { it.addedAt ?: 0L }.take(count)
}
