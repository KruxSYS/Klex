package com.kruxsys.klex.playback

import com.kruxsys.klex.playback.DolbyVision.Facts
import com.kruxsys.klex.playback.DolbyVision.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DolbyVisionTest {

    private val dvheSt = 0x100 // profile 8
    private val dvheStn = 0x20 // profile 5

    private val dvWithP7 = Facts(setOf(dvheStn, DolbyVision.PROFILE_DVHE_DTB, dvheSt), displayDolbyVision = true, hevcMain10AtSize = true)
    private val dvWithoutP7 = Facts(setOf(dvheStn, dvheSt), displayDolbyVision = true, hevcMain10AtSize = true)
    private val noDv = Facts(emptySet(), displayDolbyVision = false, hevcMain10AtSize = true)
    private val nothing = Facts(emptySet(), displayDolbyVision = false, hevcMain10AtSize = false)

    @Test
    fun constantIsMediaCodecDvheDtb() {
        // android.media.MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb
        assertEquals(0x80, DolbyVision.PROFILE_DVHE_DTB)
    }

    @Test
    fun dvDecoderWithP7PlaysDolbyVision() {
        assertEquals(Path.DOLBY_VISION, DolbyVision.p7Path(dvWithP7, hdrAllowed = true, baseLayerEnabled = true))
        assertNull(DolbyVision.p7Blocker(7, dvWithP7, hdrAllowed = true))
    }

    @Test
    fun dvDecoderWithoutP7UsesBaseLayer() {
        assertEquals(Path.BASE_LAYER, DolbyVision.p7Path(dvWithoutP7, hdrAllowed = true, baseLayerEnabled = true))
        assertNull(DolbyVision.p7Blocker(7, dvWithoutP7, hdrAllowed = true, baseLayerEnabled = true))
    }

    @Test
    fun noDvDecoderUsesBaseLayer() {
        assertEquals(Path.BASE_LAYER, DolbyVision.p7Path(noDv, hdrAllowed = true, baseLayerEnabled = true))
        assertNull(DolbyVision.p7Blocker(7, noDv, hdrAllowed = true, baseLayerEnabled = true))
    }

    @Test
    fun dvDecoderWithP7ButNoDvScreenUsesBaseLayer() {
        // Media3's own rule for profile 8: a screen without Dolby Vision gets the base layer.
        assertEquals(Path.BASE_LAYER, DolbyVision.p7Path(dvWithP7.copy(displayDolbyVision = false), hdrAllowed = true, baseLayerEnabled = true))
    }

    @Test
    fun hdrOffIsBlocked() {
        // DirectPlay.blocker says "HDR off" before it ever asks; the path agrees there is no direct play.
        assertEquals(Path.BLOCKED, DolbyVision.p7Path(dvWithP7, hdrAllowed = false))
        assertEquals(Path.BLOCKED, DolbyVision.p7Path(noDv, hdrAllowed = false))
    }

    @Test
    fun noHevcMain10IsBlocked() {
        assertEquals(Path.BLOCKED, DolbyVision.p7Path(nothing, hdrAllowed = true))
        assertEquals("Dolby Vision 7", DolbyVision.p7Blocker(7, nothing, hdrAllowed = true))
    }

    @Test
    fun baseLayerTurnedOffRulesOutDirectPlay() {
        // Path (c): without the base layer a device lacking a P7 DV decoder leaves it to the server.
        assertEquals("Dolby Vision 7", DolbyVision.p7Blocker(7, noDv, hdrAllowed = true, baseLayerEnabled = false))
        assertNull(DolbyVision.p7Blocker(7, dvWithP7, hdrAllowed = true, baseLayerEnabled = false))
    }

    @Test
    fun shippedPathRulesOutDirectPlayWithoutAP7DecoderOnADvScreen() {
        // Path (c) is what ships (BASE_LAYER_ENABLED off): only a DV decoder with P7 on a DV screen direct plays.
        assertEquals(false, DolbyVision.BASE_LAYER_ENABLED)
        assertNull(DolbyVision.p7Blocker(7, dvWithP7, hdrAllowed = true))
        assertEquals("Dolby Vision 7", DolbyVision.p7Blocker(7, dvWithoutP7, hdrAllowed = true))
        assertEquals("Dolby Vision 7", DolbyVision.p7Blocker(7, noDv, hdrAllowed = true))
        assertEquals("Dolby Vision 7", DolbyVision.p7Blocker(7, dvWithP7.copy(displayDolbyVision = false), hdrAllowed = true))
        assertEquals(Path.BLOCKED, DolbyVision.p7Path(noDv, hdrAllowed = true))
    }

    @Test
    fun otherProfilesAreNotThisRule() {
        assertNull(DolbyVision.p7Blocker(8, nothing, hdrAllowed = true))
        assertNull(DolbyVision.p7Blocker(5, nothing, hdrAllowed = true))
        assertNull(DolbyVision.p7Blocker(null, nothing, hdrAllowed = true))
    }

    @Test
    fun profileOfCodecs() {
        assertEquals(7, DolbyVision.profileOf("dvhe.07.06"))
        assertEquals(8, DolbyVision.profileOf("dvh1.08.06"))
        assertEquals(5, DolbyVision.profileOf("DVHE.05.09"))
        assertEquals(10, DolbyVision.profileOf("dav1.10.01"))
        assertEquals(9, DolbyVision.profileOf("dvav.09.05"))
        assertEquals(7, DolbyVision.profileOf("ec-3, dvhe.07.06"))
        assertNull(DolbyVision.profileOf("hvc1.2.4.L153.B0"))
        assertNull(DolbyVision.profileOf("dvhe"))
        assertNull(DolbyVision.profileOf("dvhe.xx"))
        assertNull(DolbyVision.profileOf(null))
    }

    @Test
    fun logLine() {
        val line = DolbyVision.logLine(6, noDv, Path.BASE_LAYER)
        assertEquals("DV7 compat=6 dvDecoderP7=no display=no hevcMain10=yes -> BASE_LAYER", line)
        assertTrue(DolbyVision.logLine(null, dvWithP7, Path.DOLBY_VISION).contains("compat=? dvDecoderP7=yes"))
    }
}
