package com.kruxsys.klex.playback

import com.kruxsys.klex.playback.TimeBarMarks.Span
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TimeBarMarksTest {
    private fun pieces(vararg starts: Long) = TimeBarMarks.pieces(1000f, 100_000L, starts.toList(), gap = 2f, minPiece = 6f)

    @Test
    fun withoutChaptersTheBarIsWhole() {
        assertEquals(listOf(Span(0f, 1000f)), pieces())
        assertEquals(listOf(Span(0f, 1000f)), TimeBarMarks.pieces(1000f, 0L, listOf(5_000L), 2f, 6f))
        assertEquals(emptyList<Span>(), TimeBarMarks.pieces(0f, 100_000L, listOf(5_000L), 2f, 6f))
    }

    @Test
    fun aChapterStartIsAGapInTheBar() {
        assertEquals(listOf(Span(0f, 249f), Span(251f, 499f), Span(501f, 1000f)), pieces(50_000L, 25_000L))
    }

    @Test
    fun startsAtTheEdgesOrPastTheEndCutNothing() {
        assertEquals(listOf(Span(0f, 1000f)), pieces(0L, 100_000L, 120_000L, -5L))
        assertEquals("too close to the ends", listOf(Span(0f, 1000f)), pieces(300L, 99_800L))
    }

    @Test
    fun crowdedChaptersStayABar() {
        // One every 100 ms is a pixel apart: only those with a visible piece between them are cut.
        val crowded = pieces(*LongArray(999) { (it + 1) * 100L })
        assertEquals(true, crowded.all { it.right - it.left >= 6f })
        assertEquals(1000f, crowded.last().right)
    }

    @Test
    fun aPieceIsSplitWhereThePlayedPartEnds() {
        val piece = Span(100f, 200f)
        assertEquals(Span(100f, 150f), TimeBarMarks.part(piece, 0f, 150f))
        assertEquals(Span(150f, 200f), TimeBarMarks.part(piece, 150f, 900f))
        assertNull(TimeBarMarks.part(piece, 0f, 100f))
        assertNull(TimeBarMarks.part(piece, 300f, 400f))
    }
}
