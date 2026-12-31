package com.kruxsys.klex.ui.common

import org.junit.Assert.assertEquals
import org.junit.Test

class FocusRoomTest {
    @Test
    fun `an item on screen needs no room`() {
        assertEquals(0, FocusRoom.beyond(100, 500, 0, 600))
        assertEquals(0, FocusRoom.beyond(0, 600, 0, 600))
    }

    @Test
    fun `a row focused before the scroll to it keeps its place below or above the list`() {
        assertEquals(460, FocusRoom.beyond(600, 1060, 0, 600))
        assertEquals(460, FocusRoom.beyond(-460, 0, 0, 600))
    }

    @Test
    fun `an item partly on screen needs only the part that is not`() {
        assertEquals(60, FocusRoom.beyond(200, 660, 0, 600))
        assertEquals(40, FocusRoom.beyond(-20, 440, 20, 600))
    }
}
