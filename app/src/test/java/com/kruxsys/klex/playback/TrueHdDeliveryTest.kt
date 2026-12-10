package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexPlayback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrueHdDeliveryTest {

    /** What 2.6.0 sent for a 4K HEVC device with passthrough on (and HDR on): must stay byte for byte. */
    private val hls260 =
        "append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&videoCodec=hevc)" +
            "+append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&audioCodec=ac3,eac3)" +
            "+add-limitation(scope=audioCodec&scopeName=aac&type=upperBound&name=audio.channels&value=6&replace=true)" +
            "+add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.width&value=3840&replace=true)" +
            "+add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.height&value=2160&replace=true)" +
            "+add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitrate&value=200000&replace=true)"

    @Test
    fun hlsProfileExtraUnchanged() {
        assertEquals(hls260, DirectPlay.profileExtra(hevc = true, passAudio = listOf("ac3", "eac3"), decodes4k = true, hdrToSdr = false))
        // Passthrough off, 1080p device, HDR off: as 2.6.0 built it.
        assertEquals(
            "add-limitation(scope=audioCodec&scopeName=aac&type=upperBound&name=audio.channels&value=6&replace=true)" +
                "+add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitDepth&value=8&replace=true)",
            DirectPlay.profileExtra(hevc = false, passAudio = emptyList(), decodes4k = false, hdrToSdr = true)
        )
    }

    @Test
    fun dashProfileExtraAddsTheTrueHdTarget() {
        val dash = DirectPlay.profileExtra(hevc = true, passAudio = listOf("ac3", "eac3"), decodes4k = true, hdrToSdr = false, dashTrueHd = true)
        assertEquals(
            hls260 + "+add-transcode-target(type=videoProfile&context=streaming&protocol=dash&container=mp4" +
                "&videoCodec=hevc,h264&audioCodec=truehd,eac3,ac3,aac)",
            dash
        )
        assertTrue(
            DirectPlay.profileExtra(hevc = false, passAudio = emptyList(), decodes4k = false, hdrToSdr = false, dashTrueHd = true)!!
                .endsWith("protocol=dash&container=mp4&videoCodec=h264&audioCodec=truehd,eac3,ac3,aac)")
        )
    }

    @Test
    fun dashOnlyForTrueHdPassthroughThroughTheServer() {
        assertEquals(TrueHdDelivery.DASH, TrueHdDelivery.protocol("truehd", passthroughOn = true, canPassTrueHd = true, directPlay = false))
        assertEquals(TrueHdDelivery.DASH, TrueHdDelivery.protocol("TrueHD", passthroughOn = true, canPassTrueHd = true, directPlay = false))
        // Passthrough off: Plex converts TrueHD in its HLS, as before.
        assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol("truehd", passthroughOn = false, canPassTrueHd = false, directPlay = false))
        // The TV/receiver doesn't take TrueHD.
        assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol("truehd", passthroughOn = true, canPassTrueHd = false, directPlay = false))
        // Direct play needs no stream from Plex.
        assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol("truehd", passthroughOn = true, canPassTrueHd = true, directPlay = true))
        // A Dolby Vision 5/7 video this device can't decode as DV stays on HLS (Plex's DASH keeps the DV record).
        assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol("truehd", passthroughOn = true, canPassTrueHd = true, directPlay = false, videoPlaysInDash = false))
        // Other codecs.
        listOf("eac3", "ac3", "dca", "aac", null).forEach {
            assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol(it, passthroughOn = true, canPassTrueHd = true, directPlay = false))
        }
    }

    @Test
    fun aFailedDashStreamRetriesOnceAsHls() {
        assertEquals(true, TrueHdDelivery.retryWithHls(TrueHdDelivery.DASH, alreadyRetried = false))
        assertEquals(false, TrueHdDelivery.retryWithHls(TrueHdDelivery.DASH, alreadyRetried = true))
        // HLS errors stay errors, as in 2.6.0.
        assertEquals(false, TrueHdDelivery.retryWithHls(TrueHdDelivery.HLS, alreadyRetried = false))
        // After the failure the same item asks for HLS.
        assertEquals(TrueHdDelivery.HLS, TrueHdDelivery.protocol("truehd", passthroughOn = true, canPassTrueHd = true, directPlay = false, dashFailed = true))
    }

    @Test
    fun decisionUrlForBothStartUrls() {
        assertEquals("https://h/video/:/transcode/universal/decision?a=1", PlexPlayback.decisionUrl("https://h/video/:/transcode/universal/start.m3u8?a=1"))
        assertEquals("https://h/video/:/transcode/universal/decision?a=1", PlexPlayback.decisionUrl("https://h/video/:/transcode/universal/start.mpd?a=1"))
    }

    @Test
    fun logLines() {
        assertEquals("TrueHD 55: dash, Plex audio copy (TrueHD passes through)", TrueHdDelivery.logLine("55", TrueHdDelivery.DASH, "copy"))
        assertEquals("TrueHD 55: dash, Plex audio transcode", TrueHdDelivery.logLine("55", TrueHdDelivery.DASH, "transcode"))
        assertEquals("TrueHD 55: hls, Plex audio ?", TrueHdDelivery.logLine("55", TrueHdDelivery.HLS, null))
    }
}
