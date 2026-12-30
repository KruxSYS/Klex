package com.kruxsys.klex.ui.library

import com.kruxsys.klex.LetterSearch
import com.kruxsys.klex.PlexItem

/**
 * The library page's scroll decisions, kept free of Android so they can be unit tested: which A–Z
 * letter is current, when the touch back-to-top arrow shows, and when BACK scrolls to the top.
 *
 * Positions are adapter positions in the whole list (header + hub rows + grid); the grid starts at
 * [rowsAboveGrid]. Grid indices are positions within the grid.
 */
object LibraryScroll {

    /** What the A–Z strip should do after a scroll or a page landing. */
    sealed interface LetterPick {
        /** Nothing in the grid: no letter is current. */
        data object Clear : LetterPick
        /** Only placeholders are on screen: leave the last letter as it is. */
        data object Keep : LetterPick
        data class Show(val letter: Char) : LetterPick
    }

    /**
     * An item's strip letter: its sort title (what title sort orders by and what an A–Z jump
     * searches), else its title, through the same [LetterSearch.letterOf] as the jump.
     */
    fun letterOf(item: PlexItem): Char =
        LetterSearch.letterOf(item.titleSort?.takeIf { it.isNotBlank() } ?: item.title)

    /**
     * The current letter: the first grid item on screen. While the header or hub rows are at the top
     * that is the grid's first item. A placeholder there (page not loaded yet) borrows the letter of
     * the first loaded item after it on screen; with none loaded the last letter is kept.
     *
     * [peek] reads a grid item without loading it (null = placeholder). [anchor] is an A–Z jump's
     * target (grid index) while [anchorHolds]: its letter is the one reached, whatever shares its row.
     */
    fun currentLetter(
        firstVisible: Int,
        lastVisible: Int,
        rowsAboveGrid: Int,
        gridCount: Int,
        peek: (Int) -> PlexItem?,
        anchor: Int? = null
    ): LetterPick {
        if (gridCount <= 0) return LetterPick.Clear
        if (anchor != null && anchor in 0 until gridCount) {
            return peek(anchor)?.let { LetterPick.Show(letterOf(it)) } ?: LetterPick.Keep
        }
        if (firstVisible < 0) return LetterPick.Keep
        val from = (firstVisible - rowsAboveGrid).coerceIn(0, gridCount - 1)
        val to = (lastVisible - rowsAboveGrid).coerceIn(from, gridCount - 1)
        for (i in from..to) {
            val item = peek(i) ?: continue
            return LetterPick.Show(letterOf(item))
        }
        return LetterPick.Keep
    }

    /**
     * Whether an A–Z jump's target still decides the letter: while it is anywhere on screen. The
     * fragment also drops the anchor as soon as the user moves (a drag, or focus leaving the target).
     * ✅ A jump puts the target's *row* at the top, and that row often starts with the letter before
     * (on the SHIELD a jump to M showed "Lyle, Lyle, Crocodile" first, so the strip said L). Pages
     * landing around a fresh jump can also nudge the list a row up (a slow phone emulator ended with
     * an all-L row above the first M row); only the user scrolling may take the jump's letter away.
     */
    fun anchorHolds(firstVisible: Int, lastVisible: Int, rowsAboveGrid: Int, anchor: Int?): Boolean {
        if (anchor == null || anchor < 0 || firstVisible < 0) return false
        return anchor + rowsAboveGrid in firstVisible..maxOf(firstVisible, lastVisible)
    }

    /** The letter (index) at [y] on a strip of [count] equal letters starting at [top], [height] tall in all; the nearest past its ends. */
    fun letterAt(y: Float, top: Int, height: Int, count: Int): Int? =
        if (height <= 0 || count <= 0) null else ((y - top) * count / height).toInt().coerceIn(0, count - 1)

    /**
     * The touch back-to-top arrow: shown once the grid's first row has scrolled off the top (the
     * header and hub rows are long gone by then). Never on TV, where BACK does the job.
     */
    fun showBackToTop(isTouch: Boolean, firstVisible: Int, rowsAboveGrid: Int, spanCount: Int): Boolean =
        isTouch && firstVisible >= 0 && firstVisible >= rowsAboveGrid + spanCount.coerceAtLeast(1)

    /**
     * Whether BACK should take the library back to its top instead of leaving it.
     * - Touch: whenever the list is scrolled away from the top.
     * - TV: only with focus on this screen (not in the open menu), and either the list is scrolled
     *   away from the top or focus is on a row below the header (a hub row while the header still
     *   shows), so focus can go back to the Sort chip.
     *
     * [focusedItemPos] is the adapter position of the list item holding focus (null: focus isn't in
     * the list, e.g. on the A–Z strip).
     */
    fun backGoesToTop(
        isTouch: Boolean,
        firstVisible: Int,
        focusInScreen: Boolean,
        focusedItemPos: Int?
    ): Boolean = when {
        isTouch -> firstVisible > 0
        !focusInScreen -> false
        else -> firstVisible > 0 || (focusedItemPos ?: 0) > 0
    }
}
