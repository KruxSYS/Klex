package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexSection
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinPlaybackTest {

    private fun obj(name: String) =
        JSONTokener(javaClass.classLoader!!.getResourceAsStream("jellyfin/$name.json")!!.bufferedReader().readText()).nextValue() as JSONObject

    private val caps = JellyfinCaps(listOf("h264", "hevc"), listOf("aac", "ac3"), maxBitrate = null, maxHeight = null, hdr = true)

    @Test
    fun directPlayWhenWantedAndAllowed() {
        val d = JellyfinDecision.choose(obj("playbackinfo-direct"), "00000000000000000000000000000051", wantDirect = true)
        d as JellyfinDecision.Direct
        assertTrue(d.path.startsWith("/Videos/00000000000000000000000000000051/stream?static=true&MediaSourceId=00000000000000000000000000000051"))
        assertTrue(d.path.contains("&PlaySessionId="))
        assertFalse(d.path.contains("ApiKey", ignoreCase = true))
    }

    @Test
    fun aDirectPlayableFileStillConvertsWhenThePlayerSaidNo() {
        val reply = obj("playbackinfo-direct")
        reply.getJSONArray("MediaSources").getJSONObject(0).put("TranscodingUrl", "/videos/x/master.m3u8?MediaSourceId=1&ApiKey=abc")
        val d = JellyfinDecision.choose(reply, "x", wantDirect = false)
        assertTrue(d is JellyfinDecision.Transcode)
    }

    @Test
    fun transcodeUrlLosesItsToken() {
        val d = JellyfinDecision.choose(obj("playbackinfo-transcode"), "item", wantDirect = true)
        d as JellyfinDecision.Transcode
        assertTrue(d.path.contains("/master.m3u8?"))
        assertFalse(d.path.contains("ApiKey", ignoreCase = true))
        assertTrue(d.path.contains("PlaySessionId="))
        assertEquals("VideoCodecNotSupported", d.reasons)
        assertEquals(d.playSessionId, obj("playbackinfo-transcode").getString("PlaySessionId"))
    }

    @Test
    fun errorsAndEmptyRepliesFail() {
        val err = JellyfinDecision.choose(JSONObject().put("ErrorCode", "NotAllowed"), "x", true)
        assertEquals("Your Jellyfin account isn't allowed to play this.", (err as JellyfinDecision.Fail).reason)
        assertTrue(JellyfinDecision.choose(JSONObject(), "x", true) is JellyfinDecision.Fail)
        val noUrl = JSONObject().put("MediaSources", org.json.JSONArray().put(JSONObject().put("Id", "s").put("SupportsDirectPlay", false)))
        assertTrue(JellyfinDecision.choose(noUrl, "x", true) is JellyfinDecision.Fail)
    }

    @Test
    fun stripTokenRemovesBothSpellingsOnly() {
        assertEquals("/v/m.m3u8?a=1&b=2", JellyfinDecision.stripToken("/v/m.m3u8?a=1&api_key=t&b=2"))
        assertEquals("/v/m.m3u8?a=1", JellyfinDecision.stripToken("/v/m.m3u8?a=1&ApiKey=t"))
        assertEquals("/v/m.m3u8", JellyfinDecision.stripToken("/v/m.m3u8?ApiKey=t"))
        assertEquals("/v/s?DeviceId=d", JellyfinDecision.stripToken("/v/s?&DeviceId=d&ApiKey=t"))
        assertEquals("/plain", JellyfinDecision.stripToken("/plain"))
    }

    @Test
    fun profileForDirectPlayNamesExactlyThatFile() {
        val p = JellyfinProfile.deviceProfile(caps, "mkv", "hevc", "ac3")
        val direct = p.getJSONArray("DirectPlayProfiles")
        assertEquals(1, direct.length())
        assertEquals("mkv", direct.getJSONObject(0).getString("Container"))
        assertEquals("hevc", direct.getJSONObject(0).getString("VideoCodec"))
        assertEquals(JellyfinProfile.UNLIMITED_BITRATE, p.getLong("MaxStreamingBitrate"))
    }

    /** 10-bit video on a device without a decoder for it: Jellyfin must not copy it into the stream. */
    @Test
    fun profileLimitsTheBitDepthOnlyWhenTheDeviceMust() {
        val conditions = JellyfinProfile.deviceProfile(caps.copy(maxBitDepth = 8)).getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions")
        assertEquals("VideoBitDepth", conditions.getJSONObject(0).getString("Property"))
        assertEquals("LessThanEqual", conditions.getJSONObject(0).getString("Condition"))
        assertEquals("8", conditions.getJSONObject(0).getString("Value"))
        assertEquals(0, JellyfinProfile.deviceProfile(caps).getJSONArray("CodecProfiles").length())
    }

    @Test
    fun profileForATranscodeAsksForHlsInTheCodecsTheDeviceDecodes() {
        val p = JellyfinProfile.deviceProfile(caps.copy(maxBitrate = 4_000_000, maxHeight = 720))
        assertEquals(0, p.getJSONArray("DirectPlayProfiles").length())
        val t = p.getJSONArray("TranscodingProfiles").getJSONObject(0)
        assertEquals("hls", t.getString("Protocol"))
        assertEquals("ts", t.getString("Container"))
        assertEquals("h264,hevc", t.getString("VideoCodec"))
        assertEquals("aac,ac3", t.getString("AudioCodec"))
        assertEquals(4_000_000L, p.getLong("MaxStreamingBitrate"))
        val cond = p.getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions").getJSONObject(0)
        assertEquals("Height", cond.getString("Property"))
        assertEquals("720", cond.getString("Value"))
    }

    @Test
    fun hdrOffAsksForSdrAndTextSubtitlesAreFiles() {
        val p = JellyfinProfile.deviceProfile(caps.copy(hdr = false))
        val cond = p.getJSONArray("CodecProfiles").getJSONObject(0).getJSONArray("Conditions").getJSONObject(0)
        assertEquals("VideoRangeType", cond.getString("Property"))
        assertEquals("SDR", cond.getString("Value"))
        val subs = p.getJSONArray("SubtitleProfiles")
        val methods = (0 until subs.length()).associate { subs.getJSONObject(it).getString("Format") to subs.getJSONObject(it).getString("Method") }
        assertEquals("External", methods["srt"])
        assertEquals("External", methods["subrip"])
        assertEquals("Encode", methods["pgssub"])
        assertEquals("Encode", methods["ass"])
        // No codec profile at all when nothing limits the video.
        assertEquals(0, JellyfinProfile.deviceProfile(caps).getJSONArray("CodecProfiles").length())
    }

    @Test
    fun playbackInfoBodyInTicks() {
        val b = JellyfinProfile.playbackInfoBody("u", "ms", JSONObject(), startMs = 30_000L, audioIndex = 1, subtitleIndex = null, allowDirect = false, maxBitrate = 2_000_000)
        assertEquals(300_000_000L, b.getLong("StartTimeTicks"))
        assertEquals(1, b.getInt("AudioStreamIndex"))
        assertEquals(-1, b.getInt("SubtitleStreamIndex"))
        assertFalse(b.getBoolean("EnableDirectPlay"))
        assertTrue(b.getBoolean("EnableTranscoding"))
        assertEquals(2_000_000L, b.getLong("MaxStreamingBitrate"))
        assertEquals("ms", b.getString("MediaSourceId"))
    }

    @Test
    fun reportBodiesInTicks() {
        val r = JellyfinReports.body("item", "ms", "ps", 30_000L, paused = true, direct = false, audioIndex = 2, subtitleIndex = 3, event = "pause")
        assertEquals(300_000_000L, r.getLong("PositionTicks"))
        assertEquals("Transcode", r.getString("PlayMethod"))
        assertTrue(r.getBoolean("IsPaused"))
        assertEquals("pause", r.getString("EventName"))
        assertEquals(3, r.getInt("SubtitleStreamIndex"))
        assertEquals("DirectPlay", JellyfinReports.body("i", null, null, 0, false, true, null, null).getString("PlayMethod"))
    }

    // ------------------------------------------------------------------ queries

    @Test
    fun libraryPagesUseAbsoluteOffsets() {
        val q = JellyfinQuery.libraryPage("u1", "lib1", "movie", start = 120, limit = 60, query = LibraryQuery())
        assertTrue(q.startsWith("/Items?userId=u1&ParentId=lib1&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending"))
        assertTrue(q.contains("&StartIndex=120&Limit=60&EnableTotalRecordCount=true"))
        assertTrue(JellyfinQuery.libraryPage("u1", "lib2", "show", 0, 10, LibraryQuery()).contains("IncludeItemTypes=Series"))
        assertTrue(JellyfinQuery.libraryPage("u", "l", "movie", -5, 10, LibraryQuery()).contains("StartIndex=0"))
    }

    @Test
    fun sortAndFiltersMapToJellyfin() {
        assertEquals("DateCreated,SortName" to "Descending", JellyfinQuery.sort(LibraryQuery.SORT_ADDED))
        assertEquals("ProductionYear,PremiereDate,SortName" to "Descending", JellyfinQuery.sort(LibraryQuery.SORT_YEAR))
        assertEquals("CommunityRating,SortName" to "Descending", JellyfinQuery.sort(LibraryQuery.SORT_RATING))
        assertEquals("SortName" to "Ascending", JellyfinQuery.sort(LibraryQuery.SORT_TITLE))
        val q = JellyfinQuery.libraryPage("u", "l", "movie", 0, 1, LibraryQuery(unwatched = true, inProgress = true, genreId = "g 1"))
        assertTrue(q.contains("&Filters=IsUnplayed,IsResumable"))
        assertTrue(q.contains("&GenreIds=g%201"))
    }

    @Test
    fun letterCountUsesNameLessThan() {
        val q = JellyfinQuery.letterCount("u", "l", "movie", "m", LibraryQuery())!!
        assertTrue(q.contains("&NameLessThan=M&Limit=0&EnableTotalRecordCount=true"))
        assertTrue(q.contains("SortBy=SortName"))
        assertNull(JellyfinQuery.letterCount("u", "l", "movie", "#", LibraryQuery()))
        assertNull(JellyfinQuery.letterCount("u", "l", "movie", "", LibraryQuery()))
    }

    @Test
    fun hubKeysMapToRequests() {
        val movies = PlexSection("lib1", "Movies", "movie")
        val shows = PlexSection("lib2", "Shows", "show")
        assertTrue(JellyfinQuery.hubRequest("u", JellyfinQuery.HUB_RESUME, 0, 20)!!.startsWith("/UserItems/Resume?userId=u&MediaTypes=Video&StartIndex=0&Limit=20"))
        assertTrue(JellyfinQuery.hubRequest("u", JellyfinQuery.HUB_NEXT_UP, 20, 20)!!.startsWith("/Shows/NextUp?userId=u&StartIndex=20&Limit=20"))
        assertTrue(JellyfinQuery.hubRequest("u", JellyfinQuery.resumeHub(movies), 0, 5)!!.contains("ParentId=lib1"))
        val latestMovies = JellyfinQuery.hubRequest("u", JellyfinQuery.latestHub(movies), 0, 30)!!
        assertTrue(latestMovies.contains("ParentId=lib1") && latestMovies.contains("IncludeItemTypes=Movie&SortBy=DateCreated"))
        val latestShows = JellyfinQuery.hubRequest("u", JellyfinQuery.latestHub(shows), 30, 30)!!
        assertTrue(latestShows.contains("IncludeItemTypes=Series&SortBy=DateLastContentAdded") && latestShows.contains("StartIndex=30"))
        assertNull(JellyfinQuery.hubRequest("u", "/hubs/home/recentlyAdded", 0, 1))
    }
}
