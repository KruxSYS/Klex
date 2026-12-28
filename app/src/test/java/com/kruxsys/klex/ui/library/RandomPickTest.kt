package com.kruxsys.klex.ui.library

import com.kruxsys.klex.PlexApi.PlexPage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class RandomPickTest {

    /** A library of [size] items ("0", "1", …) that reads like a server's pages of one. */
    private fun library(size: Int, asked: MutableList<Int> = ArrayList()): (Int) -> PlexPage<String> = { start ->
        asked += start
        PlexPage(size, if (start < size) listOf(start.toString()) else emptyList())
    }

    @Test
    fun everyTitleCanComeUpButNotTheLastOneAgain() {
        val random = Random(1)
        val seen = (1..500).map { RandomPick.index(5, last = 2, random = random) }.toSet()
        assertEquals(setOf<Int?>(0, 1, 3, 4), seen)
        assertEquals((0..4).toSet<Int?>(), (1..500).map { RandomPick.index(5, null, random) }.toSet())
    }

    @Test
    fun smallAndEmptyLists() {
        assertNull(RandomPick.index(0, null))
        assertEquals(0, RandomPick.index(1, last = 0))
        // A last pick from a longer list doesn't matter any more.
        assertTrue(RandomPick.index(3, last = 40)!! in 0..2)
    }

    @Test
    fun usesTheGridsCountWhenItHasOne() {
        val asked = ArrayList<Int>()
        val pick = RandomPick.pick(100, null, Random(3), library(100, asked))!!
        assertEquals(pick.first.toString(), pick.second)
        assertEquals(listOf(pick.first), asked)
    }

    @Test
    fun asksForTheCountBeforeTheGridLoaded() {
        val asked = ArrayList<Int>()
        val pick = RandomPick.pick(0, null, Random(3), library(100, asked))!!
        assertEquals(listOf(0, pick.first), asked)
        assertNull(RandomPick.pick(0, null, Random(3), library(0)))
    }

    @Test
    fun aShrunkLibraryIsTriedOnceMore() {
        // The grid still counts 1,000,000; the server has 3 left.
        val pick = RandomPick.pick(1_000_000, null, Random(3), library(3))!!
        assertTrue(pick.first in 0..2)
    }
}
