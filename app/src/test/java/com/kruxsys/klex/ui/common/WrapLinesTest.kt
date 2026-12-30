package com.kruxsys.klex.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class WrapLinesTest {

    @Test
    fun everythingThatFitsStaysOnOneLine() {
        assertEquals(listOf(listOf(0, 1, 2)), WrapLines.of(listOf(100, 100, 100), room = 324, gap = 12))
        assertEquals(324, WrapLines.width(listOf(100, 100, 100), 12))
    }

    @Test
    fun theButtonThatDoesNotFitStartsTheNextLine() {
        assertEquals(listOf(listOf(0, 1), listOf(2)), WrapLines.of(listOf(100, 100, 100), room = 323, gap = 12))
        assertEquals(listOf(listOf(0), listOf(1, 2)), WrapLines.of(listOf(300, 100, 100), room = 323, gap = 12))
    }

    @Test
    fun aButtonWiderThanTheRowGetsItsOwnLine() {
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), WrapLines.of(listOf(50, 500, 50), room = 200, gap = 12))
    }

    @Test
    fun noButtonsNoLines() {
        assertEquals(emptyList<List<Int>>(), WrapLines.of(emptyList(), room = 200, gap = 12))
        assertEquals(0, WrapLines.width(emptyList(), 12))
    }
}
