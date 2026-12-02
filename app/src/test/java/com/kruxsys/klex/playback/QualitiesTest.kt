package com.kruxsys.klex.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class QualitiesTest {

    @Test
    fun sourceTier_scopeFilmsCountByWidth() {
        assertEquals(2160, Qualities.sourceTier(3840, 1600))
        assertEquals(1080, Qualities.sourceTier(1920, 800))
        assertEquals(1080, Qualities.sourceTier(1920, 1080))
        assertEquals(720, Qualities.sourceTier(1280, 536))
    }

    @Test
    fun sourceTier_slightlyUnderStandardStillCounts() {
        // 90% tolerance: 1916x1036 crops are still 1080p.
        assertEquals(1080, Qualities.sourceTier(1916, 1036))
        assertEquals(480, Qualities.sourceTier(720, 480))
    }

    @Test
    fun sourceTier_missingSizes() {
        assertNull(Qualities.sourceTier(null, null))
        assertEquals(1080, Qualities.sourceTier(null, 1080))
        assertEquals(720, Qualities.sourceTier(1280, null))
        // Below every standard size: falls back to the raw height.
        assertEquals(144, Qualities.sourceTier(176, 144))
    }

    @Test
    fun fitsSource_hidesUpscales() {
        val q4k = Qualities.byId("t_2160")
        val q720 = Qualities.byId("4m_720")
        assertFalse(Qualities.fitsSource(q4k, 1080))
        assertTrue(Qualities.fitsSource(q720, 1080))
        assertTrue(Qualities.fitsSource(q4k, null))
        assertTrue(Qualities.fitsSource(Qualities.byId(Qualities.ORIGINAL), 480))
    }

    @Test
    fun byId_unknownFallsBackToAuto() {
        assertEquals(Qualities.AUTO, Qualities.byId("nope").id)
        assertEquals(Qualities.AUTO, Qualities.byId(null).id)
        assertEquals("2m_480", Qualities.byId("2m_480").id)
    }

    @Test
    fun capped_respectsLowerChoiceAndPullsDownHigher() {
        val cap = Qualities.byId("4m_720")
        assertSame(cap, Qualities.capped(Qualities.byId(Qualities.AUTO), cap))
        val lower = Qualities.byId("2m_480")
        assertSame(lower, Qualities.capped(lower, cap))
        assertSame(cap, Qualities.capped(Qualities.byId("t_2160"), cap))
    }

    @Test
    fun bitrateLabel() {
        assertEquals("20 Mbps", Qualities.bitrateLabel(20000))
        assertEquals("1.5 Mbps", Qualities.bitrateLabel(1500))
        assertEquals("800 kbps", Qualities.bitrateLabel(800))
        assertNull(Qualities.bitrateLabel(null))
    }

    @Test
    fun autoNamesTheServerThatDecides() {
        val auto = Qualities.byId(Qualities.AUTO)
        assertEquals("Plex decides", Qualities.noteFor(auto, jellyfin = false))
        assertEquals("Jellyfin decides", Qualities.noteFor(auto, jellyfin = true))
        val t480 = Qualities.byId("t_480")
        assertEquals(t480.note, Qualities.noteFor(t480, jellyfin = true))
    }
}
