package com.kruxsys.klex.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenEdgeTest {
    private fun beside(focusLeft: Int, focusLine: IntRange, nextRight: Int, nextLine: IntRange) =
        ScreenEdge.isBeside(focusLeft, focusLine.first, focusLine.last, nextRight, nextLine.first, nextLine.last)

    @Test fun `the card before this one is beside it`() = assertTrue(beside(400, 600..800, 380, 600..800))

    @Test fun `a button in the other half of the screen is beside, whatever its height`() =
        assertTrue(beside(960, 700..780, 500, 300..348))

    @Test fun `on the same line an overlap still counts`() = assertTrue(beside(400, 600..800, 410, 650..700))

    @Test fun `a row below that starts a little further left is not`() = assertFalse(beside(186, 400..520, 1920, 700..900))

    @Test fun `a row above that touches this one is not`() = assertFalse(beside(186, 700..900, 1920, 400..700))

    @Test fun `cards of one row share a line, the row above does not`() {
        assertTrue(ScreenEdge.onSameLine(600, 800, 600, 800))
        assertTrue(ScreenEdge.onSameLine(108, 146, 129, 147)) // a filter chip and a letter of the A-Z strip
        assertFalse(ScreenEdge.onSameLine(600, 800, 360, 560))
        assertFalse(ScreenEdge.onSameLine(600, 800, 400, 600)) // only touching
    }
}
