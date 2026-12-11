package com.kruxsys.klex.emby

import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.emby.EmbyTestFixtures.any
import com.kruxsys.klex.emby.EmbyTestFixtures.obj
import com.kruxsys.klex.jellyfin.JellyfinAuth
import com.kruxsys.klex.jellyfin.JellyfinParser
import com.kruxsys.klex.jellyfin.MbDialect
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Emby replies (rig fixtures) through the shared MediaBrowser parser. */
class EmbyParserTest {

    @Test
    fun signInAndServerInfo() {
        val info = JellyfinAuth.parseServerInfo(obj("system-info-public"))
        assertEquals("Klex Test Emby", info.name)
        assertTrue(EmbyVersion.isSupported(info.version))
        val s = JellyfinAuth.parseSignIn(obj("authenticate-by-name"))
        assertEquals("viewer", s.userName)
        assertEquals(32, s.userId.length)
        assertEquals(info.id, s.serverId)
    }

    @Test
    fun librariesAreMoviesAndShows() {
        val sections = JellyfinParser.sections(obj("user-views"))
        assertEquals(listOf("movie", "show"), sections.map { it.type })
        assertTrue(sections.all { it.key.all(Char::isDigit) }) // Emby's ids are small integers
    }

    @Test
    fun moviePageMapsCardsAndTotal() {
        val reply = obj("items-movies-page")
        val items = JellyfinParser.items(reply)
        assertEquals(54, JellyfinParser.total(reply))
        assertEquals(4, items.size)
        val m = items.first()
        assertEquals("movie", m.type)
        assertEquals("Alpha Signal 1", m.title)
        assertEquals(2020, m.year)
        assertTrue(m.thumb!!.startsWith("jf:${m.ratingKey}:Primary:"))
        assertNotNull(m.addedAt)
        assertEquals(emptyMap<String, String>(), m.guids) // the rig's NFOs carry no provider ids
    }

    @Test
    fun providerIdsAndLastPlayedFeedTheMerge() {
        val o = obj("item-movie").put("ProviderIds", JSONObject().put("Imdb", "tt0133093").put("Tmdb", "603").put("Tvdb", "0").put("Zap2It", "x"))
        o.getJSONObject("UserData").put("LastPlayedDate", "2026-12-11T10:20:19.0000000Z")
        val m = JellyfinParser.item(o)!!
        assertEquals(mapOf("imdb" to "tt0133093", "tmdb" to "603"), m.guids)
        assertEquals(1796984419L, m.lastViewedAt)
    }

    @Test
    fun resumeAndNextUp() {
        val resume = JellyfinParser.items(obj("user-items-resume"))
        val movie = resume.first { it.title == "Test Pattern One" }
        assertEquals(41_000L, movie.viewOffsetMs)
        assertFalse(movie.isWatched)
        val next = JellyfinParser.items(obj("shows-nextup")).single()
        assertEquals("episode", next.type)
        assertEquals(1, next.parentIndex)
        assertEquals(2, next.index)
        assertEquals("Test Show", next.grandparentTitle)
        assertNotNull(next.grandparentRatingKey)
    }

    @Test
    fun showSeasonsAndEpisodes() {
        val seasons = JellyfinParser.seasons(obj("show-seasons"))
        assertEquals(listOf(1, 2), seasons.map { it.index })
        val eps = JellyfinParser.episodes(obj("show-episodes"))
        assertEquals(listOf(1, 2, 3), eps.map { it.episodeIndex })
        assertTrue(eps.first().isWatched) // E1 watched on the rig
    }

    @Test
    fun detailsHaveCastGenresAndRatings() {
        val d = JellyfinParser.details(obj("item-movie"))!!
        assertEquals("Test Pattern One", d.title)
        assertTrue(d.genres.isNotEmpty())
        assertTrue(d.roles.isNotEmpty())
    }

    @Test
    fun episodePlaybackMetaUsesEmbySubtitleRoute() {
        val meta = JellyfinParser.playbackMeta(obj("item-episode"), null, MbDialect.EMBY)
        val sub = meta.streams.single { it.streamType == PlexStream.SUBTITLE }
        assertEquals("/Videos/${meta.ratingKey}/${meta.partId}/Subtitles/2/Stream.srt", sub.key)
        assertNull(sub.streamIndex) // external .srt: not a track in the file
        val audio = meta.streams.single { it.streamType == PlexStream.AUDIO }
        assertTrue(audio.selected)
        assertEquals("h264", meta.videoCodec)
        assertEquals(emptyList<Any>(), meta.markers)
        assertFalse(meta.hasPreviewThumbs)
    }

    @Test
    fun mkvMovieMeta() {
        val meta = JellyfinParser.playbackMeta(obj("item-movie-mkv"), null, MbDialect.EMBY)
        assertEquals("hevc", meta.videoCodec)
        assertEquals("ac3", meta.audioCodec)
        assertNull(meta.doviProfile)
        assertNull(meta.hdrFormat) // SDR
    }

    @Test
    fun chapterMarkersBecomeSkipPrompts() {
        val o = obj("item-episode")
        val runTicks = o.getLong("RunTimeTicks")
        fun ch(type: String, sec: Long) = JSONObject().put("StartPositionTicks", sec * 10_000_000L).put("MarkerType", type).put("Name", type)
        o.put("Chapters", JSONArray().put(ch("Chapter", 0)).put(ch("IntroStart", 5)).put(ch("IntroEnd", 25)).put(ch("Chapter", 30)).put(ch("CreditsStart", 50)))
        val meta = JellyfinParser.playbackMeta(o, null, MbDialect.EMBY)
        assertEquals(listOf("intro", "credits"), meta.markers.map { it.type })
        assertEquals(5_000L, meta.markers[0].startMs)
        assertEquals(25_000L, meta.markers[0].endMs)
        assertEquals(50_000L, meta.markers[1].startMs)
        assertEquals(runTicks / 10_000L, meta.markers[1].endMs)
        assertTrue(meta.markers[1].final)
        // An intro start with no end is no prompt; plain chapters stay chapters.
        o.put("Chapters", JSONArray().put(ch("IntroStart", 5)).put(ch("Chapter", 30)))
        assertTrue(JellyfinParser.playbackMeta(o, null, MbDialect.EMBY).markers.isEmpty())
    }

    @Test
    fun embyHdrAndDolbyVisionFromExtendedTypes() {
        fun video(range: String?, sub: String?) = JSONObject().apply { range?.let { put("VideoRange", it) }; sub?.let { put("ExtendedVideoSubType", it) } }
        assertEquals("DOVIWithEL", JellyfinParser.embyRangeType(video("HDR", "DoviProfile76")))
        assertEquals("DOVIWithHDR10", JellyfinParser.embyRangeType(video("HDR", "DoviProfile81")))
        assertEquals("DOVI", JellyfinParser.embyRangeType(video("HDR", "DoviProfile50")))
        assertEquals("HDR10", JellyfinParser.embyRangeType(video("HDR 10", "Hdr10")))
        assertEquals("HDR10Plus", JellyfinParser.embyRangeType(video("HDR", "Hdr10Plus")))
        assertEquals("HLG", JellyfinParser.embyRangeType(video("HLG", "None")))
        assertEquals("SDR", JellyfinParser.embyRangeType(video("SDR", "None")))
        assertNull(JellyfinParser.embyRangeType(video(null, null)))
        // Through the meta: a P7 Emby file reads as Dolby Vision 7.
        val o = obj("item-movie-mkv")
        val v = o.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams").getJSONObject(0)
        v.put("VideoRange", "HDR").put("ExtendedVideoSubType", "DoviProfile76").put("ExtendedVideoType", "DolbyVision")
        assertEquals(7, JellyfinParser.playbackMeta(o, null, MbDialect.EMBY).doviProfile)
    }

    @Test
    fun latestIsABareArray() {
        assertTrue(any("items-latest") is JSONArray)
        assertEquals(4, JellyfinParser.items(any("items-latest")).size)
    }
}
