package com.kruxsys.klex.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TenBitVideoTest {
    private val hevcMain = 0x1
    private val hevcMain10 = 0x2
    private val hevcMain10Hdr10 = 0x1000
    private val avcHigh = 0x8
    private val avcHigh10 = 0x10

    private fun plays(codec: String, bitDepth: Int?, isHdr: Boolean, vararg listed: Int) =
        TenBitVideo.decodes(TenBitVideo.profilesNeeded(codec, bitDepth, isHdr), listed.toList())

    @Test
    fun eightBitVideoNeedsNothingSpecial() {
        assertNull(TenBitVideo.profilesNeeded("hevc", 8, isHdr = false))
        assertNull(TenBitVideo.profilesNeeded("h264", null, isHdr = false))
        assertTrue(plays("hevc", 8, false, hevcMain))
    }

    @Test
    fun hdr10NeedsATenBitDecoder() {
        assertFalse(plays("hevc", 10, true, hevcMain))
        assertTrue(plays("hevc", 10, true, hevcMain, hevcMain10))
        assertTrue(plays("hevc", 10, true, hevcMain10Hdr10))
        assertFalse("the server left the bit depth out", plays("hevc", null, true, hevcMain))
    }

    /** Common for anime; hardware decoders don't take it. */
    @Test
    fun tenBitH264() {
        assertFalse(plays("h264", 10, false, avcHigh))
        assertTrue(plays("h264", 10, false, avcHigh, avcHigh10))
    }

    @Test
    fun namesAndUnknownCodecs() {
        assertFalse(plays("H265", 10, true, hevcMain))
        assertNull(TenBitVideo.profilesNeeded("mpeg2video", 10, false))
        assertNull(TenBitVideo.profilesNeeded(null, 10, true))
    }

    /** Some vendors' decoders list no profiles at all. */
    @Test
    fun aDecoderThatListsNothingIsTrusted() = assertTrue(plays("hevc", 10, true))
}
