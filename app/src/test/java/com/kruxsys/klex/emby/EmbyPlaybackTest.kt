package com.kruxsys.klex.emby

import com.kruxsys.klex.emby.EmbyTestFixtures.obj
import com.kruxsys.klex.jellyfin.JellyfinCaps
import com.kruxsys.klex.jellyfin.JellyfinDecision
import com.kruxsys.klex.jellyfin.JellyfinProfile
import com.kruxsys.klex.jellyfin.MbDialect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Emby PlaybackInfo: the request Klex sends and what it plays from the reply. */
class EmbyPlaybackTest {

    @Test
    fun directPlayWhenWantedAndAllowed() {
        val d = JellyfinDecision.choose(obj("playbackinfo-direct"), "78", wantDirect = true, dialect = MbDialect.EMBY)
        d as JellyfinDecision.Direct
        assertTrue(d.path, d.path.startsWith("/Videos/78/stream?static=true&MediaSourceId=mediasource_78&PlaySessionId="))
        assertFalse(d.path.contains("api_key"))
        assertEquals("http://h:8096/emby" + d.path, MbDialect.EMBY.url("http://h:8096", d.path))
    }

    @Test
    fun transcodeUrlLosesItsToken() {
        val d = JellyfinDecision.choose(obj("playbackinfo-transcode"), "78", wantDirect = false, dialect = MbDialect.EMBY)
        d as JellyfinDecision.Transcode
        assertTrue(d.path, d.path.startsWith("/videos/78/master.m3u8?"))
        assertFalse(d.path, d.path.contains("api_key", ignoreCase = true))
        assertTrue(d.path.contains("MaxHeight=480"))
        assertEquals("ContainerNotSupported,DirectPlayError", d.reasons?.replace("%2C", ","))
        assertTrue(d.playSessionId!!.isNotBlank())
        // Relative to Emby's /emby API path.
        assertTrue(MbDialect.EMBY.url("http://h:8096", d.path).startsWith("http://h:8096/emby/videos/78/master.m3u8?"))
    }

    @Test
    fun errorsNameEmby() {
        val d = JellyfinDecision.choose(obj("playbackinfo-direct").put("ErrorCode", "NotAllowed"), "78", true, MbDialect.EMBY)
        assertEquals("Your Emby account isn't allowed to play this.", (d as JellyfinDecision.Fail).reason)
    }

    @Test
    fun profileHdrOffUsesVideoRange() {
        val caps = JellyfinCaps(listOf("h264", "hevc"), listOf("aac", "ac3"), maxBitrate = 3_000_000L, maxHeight = 480, hdr = false)
        fun conditions(p: org.json.JSONObject): Map<String, String> {
            val c = p.getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions")
            return (0 until c.length()).associate { c.getJSONObject(it).getString("Property") to c.getJSONObject(it).getString("Value") }
        }
        val emby = conditions(JellyfinProfile.deviceProfile(caps, dialect = MbDialect.EMBY))
        assertEquals(mapOf("Height" to "480", "VideoRange" to "SDR"), emby)
        assertEquals(mapOf("Height" to "480", "VideoRangeType" to "SDR"), conditions(JellyfinProfile.deviceProfile(caps)))
    }

    @Test
    fun playbackInfoBodyMarksPlayback() {
        val profile = JellyfinProfile.deviceProfile(JellyfinCaps(listOf("h264"), listOf("aac"), null, null, hdr = true), "mp4", "h264", "aac", MbDialect.EMBY)
        val body = JellyfinProfile.playbackInfoBody("u1", "mediasource_78", profile, 41_000L, 1, null, allowDirect = true, maxBitrate = null, dialect = MbDialect.EMBY)
        assertTrue(body.getBoolean("IsPlayback"))
        assertEquals(410_000_000L, body.getLong("StartTimeTicks"))
        assertEquals(-1, body.getInt("SubtitleStreamIndex"))
        assertFalse(JellyfinProfile.playbackInfoBody("u1", null, profile, 0, null, null, true, null).has("IsPlayback"))
    }
}
