package com.kruxsys.klex.playback

import com.kruxsys.klex.playback.StreamInfo.Delivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamInfoTest {
    @Test
    fun saysHowItPlaysInPlainWords() {
        assertEquals("Playing the original file", StreamInfo.how(Delivery.ORIGINAL, "Plex", null))
        assertEquals("Playing the downloaded copy", StreamInfo.how(Delivery.DOWNLOADED, "Plex", null))
        assertEquals("Converted by Plex", StreamInfo.how(Delivery.CONVERTED, "Plex", null))
        assertEquals(
            "Original picture, sound converted by Emby because this device can't play DTS sound and passthrough is off",
            StreamInfo.how(Delivery.SOUND_CONVERTED, "Emby", "dts audio, passthrough off")
        )
    }

    @Test
    fun everyReasonOfTheDirectPlayCheckIsWords() {
        assertEquals("HDR is off", StreamInfo.why("HDR off"))
        assertEquals("this device can't open AVI files", StreamInfo.why("avi container"))
        assertEquals("this device can't play VC-1 video", StreamInfo.why("vc1 video"))
        assertEquals("this device can't play 4K HEVC video", StreamInfo.why("hevc 4K"))
        assertEquals("this device can't play 10-bit HEVC video", StreamInfo.why("hevc 10-bit"))
        assertEquals("this device can't play this kind of Dolby Vision", StreamInfo.why("Dolby Vision 7"))
        assertEquals("this device can't play TrueHD sound", StreamInfo.why("truehd audio"))
        assertEquals("its subtitles have to be drawn into the picture", StreamInfo.why("pgs subtitles"))
        assertEquals("playing originals is off in Settings", StreamInfo.why("off in Settings"))
        assertEquals("Converted by Plex because the original failed on this device", StreamInfo.how(Delivery.CONVERTED, "Plex", StreamInfo.FAILED))
        for (silent in listOf(null, "", "no file", "unknown container", "the server converts it", "ERROR_CODE_DECODING_FAILED")) {
            assertNull("$silent", StreamInfo.why(silent))
        }
    }

    @Test
    fun whatTheServerKeptAsItIs() {
        assertEquals(Delivery.REPACKAGED, StreamInfo.plexDelivery("copy", "copy"))
        assertEquals(Delivery.SOUND_CONVERTED, StreamInfo.plexDelivery("copy", "transcode"))
        assertEquals(Delivery.CONVERTED, StreamInfo.plexDelivery("transcode", "copy"))
        assertEquals(Delivery.CONVERTED, StreamInfo.plexDelivery(null, null))
        assertEquals(Delivery.REPACKAGED, StreamInfo.mediaBrowserDelivery("ContainerNotSupported"))
        assertEquals(Delivery.SOUND_CONVERTED, StreamInfo.mediaBrowserDelivery("ContainerNotSupported, AudioCodecNotSupported"))
        assertEquals(Delivery.CONVERTED, StreamInfo.mediaBrowserDelivery("VideoCodecNotSupported,AudioCodecNotSupported"))
        assertEquals(Delivery.CONVERTED, StreamInfo.mediaBrowserDelivery(null))
    }

    @Test
    fun pictureAndSoundAreNamedLikeOnTheDetailsPage() {
        assertEquals("4K HDR10", StreamInfo.picture(3840, 1600, "HDR10", fileIsHdr = true))
        assertEquals("1080p", StreamInfo.picture(1920, 800, null, fileIsHdr = false))
        assertEquals("1080p SDR", StreamInfo.picture(1920, 1080, null, fileIsHdr = true))
        assertNull(StreamInfo.picture(0, 0, null, fileIsHdr = false))
        assertEquals("Dolby Digital 5.1", StreamInfo.sound("audio/ac3", 6))
        assertEquals("TrueHD Atmos 7.1", StreamInfo.sound("audio/true-hd", 8, atmos = true))
        assertEquals("DD+ Atmos 5.1", StreamInfo.sound("audio/eac3-joc", 6, atmos = true))
        assertEquals("AAC Stereo", StreamInfo.sound("audio/mp4a-latm", 2))
        assertEquals("DTS-HD MA 7.1", StreamInfo.sound("audio/vnd.dts.hd", 8))
    }

    @Test
    fun technicalDetailLeavesOutWhatIsUnknown() {
        assertEquals(
            "3840×2160 · hvc1.2.4.L153 · 23.98 fps · 62.3 Mbps · true-hd 8 ch · DASH · 0 frames dropped",
            StreamInfo.technical(3840, 2160, "hvc1.2.4.L153", 23.976f, 62_300_000, "audio/true-hd", 8, 0, listOf("DASH", null))
        )
        assertEquals("avc · 25 fps · 1 frame dropped", StreamInfo.technical(-1, -1, "video/avc", 25f, -1, null, 0, 1))
        assertEquals("", StreamInfo.technical(0, 0, null, -1f, 0, null, 0, null))
    }
}
