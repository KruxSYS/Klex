package com.kruxsys.klex.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One frame with a single channel sounding goes in; where does it come out? */
class AudioEffectsProcessorTest {

    private fun run(channels: Int, sounding: Int, mask: Int? = null, stereo: Boolean = true, vocal: Int = 0): List<Float> {
        val p = AudioEffectsProcessor()
        p.downmixToStereo = stereo
        p.vocalBoost = vocal
        p.channelMask = mask
        val out = p.configure(AudioFormat(48_000, channels, C.ENCODING_PCM_FLOAT))
        p.flush(AudioProcessor.StreamMetadata.DEFAULT)
        val input = ByteBuffer.allocateDirect(channels * 4).order(ByteOrder.nativeOrder())
        for (c in 0 until channels) input.putFloat(if (c == sounding) 0.4f else 0f)
        input.flip()
        p.queueInput(input)
        val o = p.output.order(ByteOrder.nativeOrder())
        return List(out.channelCount) { o.getFloat() }
    }

    private fun assertLeft(v: List<Float>) = assertTrue("$v", v[0] > 0.1f && v[1] == 0f)
    private fun assertRight(v: List<Float>) = assertTrue("$v", v[1] > 0.1f && v[0] == 0f)
    private fun assertMiddle(v: List<Float>) = assertTrue("$v", v[0] > 0.1f && v[0] == v[1])
    private fun assertSilent(v: List<Float>) = assertEquals(listOf(0f, 0f), v)

    @Test
    fun surround51() {
        assertLeft(run(6, 0)); assertRight(run(6, 1)); assertMiddle(run(6, 2))
        assertSilent(run(6, 3))
        assertLeft(run(6, 4)); assertRight(run(6, 5))
    }

    @Test
    fun surround71() {
        assertMiddle(run(8, 2)); assertSilent(run(8, 3))
        assertLeft(run(8, 4)); assertRight(run(8, 5)); assertLeft(run(8, 6)); assertRight(run(8, 7))
    }

    /** ✅ Android orders 6.1 back left, back right, back centre. The back centre came out on the right only. */
    @Test
    fun surround61() {
        assertMiddle(run(7, 2))
        assertLeft(run(7, 4)); assertRight(run(7, 5)); assertMiddle(run(7, 6))
    }

    /** FL FR FC BC, the usual 4.0 of old films, when the decoder says so; else four corners. */
    @Test
    fun fourChannels() {
        val frontAndBackCentre = 0x4 or 0x8 or 0x10 or 0x400
        assertMiddle(run(4, 2, frontAndBackCentre)); assertMiddle(run(4, 3, frontAndBackCentre))
        assertLeft(run(4, 2)); assertRight(run(4, 3))
    }

    /** A mask for another number of channels says nothing. */
    @Test
    fun aMaskThatDoesNotFitIsIgnored() = assertMiddle(run(6, 2, mask = 0x4 or 0x8))

    /** ✅ Vocal boost lifts the centre, and with none it leaves the back speakers alone. */
    @Test
    fun vocalBoostFindsTheCentre() {
        assertTrue(run(6, 2, stereo = false, vocal = 3)[2] > 0.4f)
        assertEquals(0.4f, run(4, 2, stereo = false, vocal = 3)[2], 0.001f)
        assertTrue(run(4, 2, mask = 0x4 or 0x8 or 0x10 or 0x400, stereo = false, vocal = 3)[2] > 0.4f)
    }
}
