package com.kruxsys.klex.ui.library

import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.plexChildItems
import com.kruxsys.klex.ui.library.LibraryScroll.LetterPick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.xml.parsers.DocumentBuilderFactory

class LibraryScrollTest {
    @Test
    fun aFingerOnTheStripPicksTheLetterUnderIt() {
        fun at(y: Float) = LibraryScroll.letterAt(y, top = 12, height = 270, count = 27)
        assertEquals(0, at(12f))
        assertEquals(1, at(22.5f))
        assertEquals(26, at(281f))
        assertEquals(0, at(-40f))   // slid off its top
        assertEquals(26, at(900f))  // and its bottom
        assertNull(LibraryScroll.letterAt(5f, top = 0, height = 0, count = 27)) // not laid out
    }


    private fun item(title: String, titleSort: String? = null) =
        PlexItem(ratingKey = "1", title = title, type = "movie", titleSort = titleSort)

    // ---------------- letterOf ----------------

    @Test
    fun letterComesFromSortTitleBeforeTitle() {
        assertEquals('M', LibraryScroll.letterOf(item("The Matrix", "Matrix")))
        assertEquals('T', LibraryScroll.letterOf(item("The Matrix")))
        assertEquals('T', LibraryScroll.letterOf(item("The Matrix", "  ")))
    }

    @Test
    fun lowercaseDigitsAndPunctuation() {
        assertEquals('A', LibraryScroll.letterOf(item("alien")))
        assertEquals('#', LibraryScroll.letterOf(item("2001: A Space Odyssey")))
        assertEquals('#', LibraryScroll.letterOf(item("[REC]")))
        assertEquals('#', LibraryScroll.letterOf(item("")))
    }

    @Test
    fun titleSortIsParsed() {
        val xml = """<MediaContainer size="2">
            <Video ratingKey="10" title="The Matrix" titleSort="Matrix" type="movie"/>
            <Directory ratingKey="11" title="Andor" type="show"/>
        </MediaContainer>"""
        val root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray())).documentElement
        val items = plexChildItems(root)
        assertEquals("Matrix", items[0].titleSort)
        assertNull(items[1].titleSort)
        assertEquals('M', LibraryScroll.letterOf(items[0]))
        assertEquals('A', LibraryScroll.letterOf(items[1]))
    }

    // ---------------- currentLetter ----------------

    private val titles = listOf("Alpha", "Bravo", "Charlie", "Delta", "Echo", "Foxtrot", "Golf", "Hotel")
    private val loaded: (Int) -> PlexItem? = { i -> titles.getOrNull(i)?.let { item(it) } }

    @Test
    fun headerAndHubsAtTopShowTheFirstGridItem() {
        // Header + 2 hub rows above the grid; the grid isn't on screen yet.
        assertEquals(LetterPick.Show('A'), LibraryScroll.currentLetter(0, 2, rowsAboveGrid = 3, gridCount = 8, peek = loaded))
    }

    @Test
    fun midGridShowsTheFirstVisibleItem() {
        assertEquals(LetterPick.Show('E'), LibraryScroll.currentLetter(3 + 4, 3 + 7, rowsAboveGrid = 3, gridCount = 8, peek = loaded))
    }

    @Test
    fun placeholderBorrowsTheNextLoadedItemOnScreen() {
        val peek: (Int) -> PlexItem? = { i -> if (i < 5) null else loaded(i) }
        assertEquals(LetterPick.Show('F'), LibraryScroll.currentLetter(1 + 3, 1 + 7, rowsAboveGrid = 1, gridCount = 8, peek = peek))
    }

    @Test
    fun onlyPlaceholdersKeepTheLastLetter() {
        assertEquals(LetterPick.Keep, LibraryScroll.currentLetter(1, 8, rowsAboveGrid = 1, gridCount = 500, peek = { null }))
        assertEquals(LetterPick.Keep, LibraryScroll.currentLetter(-1, -1, rowsAboveGrid = 1, gridCount = 8, peek = loaded))
    }

    @Test
    fun emptyGridClears() {
        assertEquals(LetterPick.Clear, LibraryScroll.currentLetter(0, 0, rowsAboveGrid = 1, gridCount = 0, peek = loaded))
    }

    @Test
    fun lastVisibleBeforeTheGridStillReadsTheFirstItem() {
        // Only the header is laid out (lastVisible 0) but the grid has items.
        assertEquals(LetterPick.Show('A'), LibraryScroll.currentLetter(0, 0, rowsAboveGrid = 1, gridCount = 8, peek = loaded))
    }

    @Test
    fun jumpAnchorWinsWhileItIsOnScreen() {
        // 5 columns, header only above the grid. A jump to grid index 7 ("Hotel") puts row 1 (5..9) on top,
        // which starts with "Foxtrot": the anchor's letter is shown, not the row's first.
        assertTrue(LibraryScroll.anchorHolds(firstVisible = 1 + 5, lastVisible = 1 + 9, rowsAboveGrid = 1, anchor = 7))
        assertEquals(LetterPick.Show('H'), LibraryScroll.currentLetter(1 + 5, 1 + 9, 1, 8, loaded, anchor = 7))
        // Anchor still loading: keep the picked letter.
        assertEquals(LetterPick.Keep, LibraryScroll.currentLetter(1 + 5, 1 + 9, 1, 8, { null }, anchor = 7))
    }

    @Test
    fun jumpAnchorSurvivesARowOfDriftButNotLeavingTheScreen() {
        // Pages landing nudged the list a row up: the target's row is second on screen. Still the anchor.
        assertTrue(LibraryScroll.anchorHolds(firstVisible = 1, lastVisible = 1 + 9, rowsAboveGrid = 1, anchor = 7))
        // Target scrolled off below or above: the first-visible rule again.
        assertFalse(LibraryScroll.anchorHolds(firstVisible = 1, lastVisible = 1 + 4, rowsAboveGrid = 1, anchor = 7))
        assertFalse(LibraryScroll.anchorHolds(firstVisible = 1 + 10, lastVisible = 1 + 20, rowsAboveGrid = 1, anchor = 7))
        assertFalse(LibraryScroll.anchorHolds(firstVisible = 6, lastVisible = 12, rowsAboveGrid = 1, anchor = null))
        assertFalse(LibraryScroll.anchorHolds(firstVisible = -1, lastVisible = -1, rowsAboveGrid = 1, anchor = 0))
    }

    // ---------------- showBackToTop ----------------

    @Test
    fun arrowNeverOnTv() {
        assertFalse(LibraryScroll.showBackToTop(isTouch = false, firstVisible = 500, rowsAboveGrid = 1, spanCount = 5))
    }

    @Test
    fun arrowAfterTheFirstGridRowOnTouch() {
        // Header only above the grid, 3 columns: grid row 2 starts at list position 4.
        assertFalse(LibraryScroll.showBackToTop(true, firstVisible = 0, rowsAboveGrid = 1, spanCount = 3))
        assertFalse(LibraryScroll.showBackToTop(true, firstVisible = 1, rowsAboveGrid = 1, spanCount = 3))
        assertFalse(LibraryScroll.showBackToTop(true, firstVisible = 3, rowsAboveGrid = 1, spanCount = 3))
        assertTrue(LibraryScroll.showBackToTop(true, firstVisible = 4, rowsAboveGrid = 1, spanCount = 3))
        // With two hub rows the threshold moves down by two.
        assertFalse(LibraryScroll.showBackToTop(true, firstVisible = 4, rowsAboveGrid = 3, spanCount = 3))
        assertTrue(LibraryScroll.showBackToTop(true, firstVisible = 6, rowsAboveGrid = 3, spanCount = 3))
        assertFalse(LibraryScroll.showBackToTop(true, firstVisible = -1, rowsAboveGrid = 1, spanCount = 3))
    }

    // ---------------- backGoesToTop ----------------

    @Test
    fun touchBackScrollsUpOnlyWhenScrolled() {
        assertTrue(LibraryScroll.backGoesToTop(isTouch = true, firstVisible = 12, focusInScreen = false, focusedItemPos = null))
        assertFalse(LibraryScroll.backGoesToTop(isTouch = true, firstVisible = 0, focusInScreen = false, focusedItemPos = null))
        assertFalse(LibraryScroll.backGoesToTop(isTouch = true, firstVisible = -1, focusInScreen = false, focusedItemPos = null))
    }

    @Test
    fun tvBackFromTheGridOrTheStrip() {
        // Deep in the grid, focus on a card.
        assertTrue(LibraryScroll.backGoesToTop(false, firstVisible = 40, focusInScreen = true, focusedItemPos = 44))
        // Focus on the A–Z strip (not a list item) while scrolled.
        assertTrue(LibraryScroll.backGoesToTop(false, firstVisible = 40, focusInScreen = true, focusedItemPos = null))
        // A hub row while the header still shows: back to the Sort chip, as before.
        assertTrue(LibraryScroll.backGoesToTop(false, firstVisible = 0, focusInScreen = true, focusedItemPos = 1))
    }

    @Test
    fun tvBackAtTheTopOrFromTheMenuPasses() {
        // On the chips at the top: the menu opens.
        assertFalse(LibraryScroll.backGoesToTop(false, firstVisible = 0, focusInScreen = true, focusedItemPos = 0))
        // On the strip at the top.
        assertFalse(LibraryScroll.backGoesToTop(false, firstVisible = 0, focusInScreen = true, focusedItemPos = null))
        // Focus is in the open menu: the menu handles BACK even though the list is scrolled.
        assertFalse(LibraryScroll.backGoesToTop(false, firstVisible = 40, focusInScreen = false, focusedItemPos = null))
    }
}
