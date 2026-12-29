package com.kruxsys.klex.playback

import com.kruxsys.klex.playback.FocusChain.Neighbours
import org.junit.Assert.assertEquals
import org.junit.Test

class FocusChainTest {
    private val back = 1; private val play = 2; private val forward = 3; private val next = 4; private val gear = 5; private val stop = 6

    /** Every visible button is reached by RIGHT alone, and LEFT undoes each step. */
    private fun assertRound(ids: List<Int>) {
        val chain = FocusChain.of(ids)
        val walk = generateSequence(ids.first()) { chain.getValue(it).right }.take(ids.size + 1).toList()
        assertEquals(ids + ids.first(), walk)
        for (id in ids) assertEquals(id, chain.getValue(chain.getValue(id).right).left)
    }

    @Test
    fun anEpisodeWithANextOne() = assertRound(listOf(back, play, forward, next, gear, stop))

    /** A movie, or a series' last episode: RIGHT from skip forward goes past the hidden Next. */
    @Test
    fun withoutNext() {
        val ids = listOf(back, play, forward, gear, stop)
        assertRound(ids)
        assertEquals(Neighbours(left = play, right = gear), FocusChain.of(ids)[forward])
        assertEquals(forward, FocusChain.of(ids)[gear]?.left)
    }

    @Test
    fun oneOrNone() {
        assertEquals(mapOf(play to Neighbours(play, play)), FocusChain.of(listOf(play)))
        assertEquals(emptyMap<Int, Neighbours>(), FocusChain.of(emptyList()))
    }
}
