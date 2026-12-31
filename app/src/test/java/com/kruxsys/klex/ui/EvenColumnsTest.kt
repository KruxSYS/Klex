package com.kruxsys.klex.ui

import com.kruxsys.klex.ui.common.evenColumnStart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EvenColumnsTest {
    private val room = 996
    private val card = 260
    private val inset = 6

    /** Where the picture of each column starts and ends in the grid. */
    private fun pictures(columns: Int) = (0 until columns).map { c ->
        val card0 = c * room / columns + evenColumnStart(room, card, inset, columns, c)!!
        (card0 + inset) to (card0 + card - inset)
    }

    @Test fun `the first and last pictures stand on the edges`() {
        val p = pictures(3)
        assertEquals(0, p.first().first)
        assertEquals(room, p.last().second)
    }

    @Test fun `the gaps between the columns are the same`() {
        val gaps = pictures(3).zipWithNext { a, b -> b.first - a.second }
        assertEquals(gaps[0].toDouble(), gaps[1].toDouble(), 1.0)
    }

    @Test fun `one column or cards that don't fit are left alone`() {
        assertNull(evenColumnStart(room, card, inset, 1, 0))
        assertNull(evenColumnStart(room, 400, inset, 3, 1))
    }
}
