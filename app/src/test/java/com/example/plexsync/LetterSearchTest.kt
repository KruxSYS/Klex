package com.example.plexsync

import org.junit.Assert.assertEquals
import org.junit.Test

class LetterSearchTest {

    /** A sorted library: [counts] titles per letter, in order. */
    private fun library(vararg counts: Pair<Char, Int>): List<String> =
        counts.flatMap { (c, n) -> (0 until n).map { i -> if (c == '#') "1$i" else "$c title $i" } }

    private var fetches = 0

    private fun find(titles: List<String>, target: Char, pageSize: Int = 10): Int {
        fetches = 0
        return LetterSearch.findStart(titles.size, pageSize, target, LetterSearch::letterOf) { start, size ->
            fetches++
            titles.drop(start).take(size)
        }
    }

    private fun expected(titles: List<String>, target: Char): Int =
        titles.indexOfFirst { LetterSearch.letterOf(it) >= target }.let { if (it < 0) titles.size - 1 else it }

    /** Regression: C spanning several pages was entered at the probed page, not its first title. */
    @Test
    fun letterSpanningPagesStartsAtItsFirstTitle() {
        val titles = library('#' to 3, 'A' to 40, 'B' to 57, 'C' to 51, 'D' to 30, 'Z' to 9)
        assertEquals(100, find(titles, 'C'))
    }

    @Test
    fun matchesLinearSearchForEveryLetterAndPageSize() {
        val titles = library('#' to 5, 'A' to 33, 'C' to 1, 'D' to 120, 'M' to 17, 'S' to 64, 'T' to 2)
        for (pageSize in listOf(1, 7, 10, 120, 500)) {
            for (target in listOf('#') + ('A'..'Z')) {
                assertEquals("letter $target page $pageSize", expected(titles, target), find(titles, target, pageSize))
            }
        }
    }

    @Test
    fun missingLetterLandsOnTheNextOne() {
        val titles = library('A' to 20, 'D' to 20)
        assertEquals(20, find(titles, 'B'))
        assertEquals(39, find(titles, 'Z')) // after everything: the end
    }

    @Test
    fun fetchesAreLogarithmic() {
        val titles = library('A' to 3000, 'B' to 3000)
        find(titles, 'B', pageSize = 120)
        assert(fetches <= 7) { "fetches=$fetches" }
    }

    @Test
    fun emptyOrShrunkLibrary() {
        assertEquals(0, LetterSearch.findStart(0, 120, 'A', LetterSearch::letterOf) { _, _ -> emptyList() })
        // The server says 50 items but only returns the first 20 (the library shrank meanwhile).
        val titles = library('A' to 10, 'B' to 10)
        val start = LetterSearch.findStart(50, 10, 'B', LetterSearch::letterOf) { s, n -> titles.drop(s).take(n) }
        assertEquals(10, start)
    }

    @Test
    fun letterOfNormalises() {
        assertEquals('#', LetterSearch.letterOf(null))
        assertEquals('#', LetterSearch.letterOf("  "))
        assertEquals('#', LetterSearch.letterOf("2001"))
        assertEquals('A', LetterSearch.letterOf(" alien"))
        assertEquals('#', LetterSearch.letterOf("Élan"))
    }
}
