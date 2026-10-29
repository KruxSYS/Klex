package com.example.plexsync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StableSessionIdsTest {

    private var counter = 0
    private val ids = StableSessionIds(max = 3) { key -> "s_${key}_${counter++}" }

    @Test
    fun sameKeyKeepsItsSession() {
        val a = ids.getOrCreate("1")
        assertEquals(a, ids.getOrCreate("1"))
        assertEquals(a, ids.get("1"))
    }

    @Test
    fun removeGivesANewSessionNextTime() {
        val a = ids.getOrCreate("1")
        assertEquals(a, ids.remove("1"))
        assertNotEquals(a, ids.getOrCreate("1"))
    }

    /** Regression: hitting the cap cleared every session, including the one playing. */
    @Test
    fun capDropsOldestNotTheLiveSession() {
        val live = ids.getOrCreate("live")
        ids.getOrCreate("2")
        ids.getOrCreate("3")
        ids.get("live") // still in use: the player keeps asking for it
        ids.getOrCreate("4")
        ids.getOrCreate("5")
        assertEquals(3, ids.size())
        assertEquals(live, ids.get("live"))
        assertNull(ids.get("2"))
        assertNull(ids.get("3"))
    }
}
