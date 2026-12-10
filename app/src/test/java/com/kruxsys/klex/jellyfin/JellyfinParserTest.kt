package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.PlexStream
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Mapping of Jellyfin replies (sanitised fixtures from the test rig, Jellyfin 10.11.11) into Klex's models. */
class JellyfinParserTest {

    private fun fixture(name: String): Any =
        JSONTokener(javaClass.classLoader!!.getResourceAsStream("jellyfin/$name.json")?.bufferedReader()?.readText() ?: error("missing $name")).nextValue()

    private fun obj(name: String) = fixture(name) as JSONObject

    @Test
    fun movieCard() {
        val m = JellyfinParser.item(obj("item-movie"))!!
        assertEquals("movie", m.type)
        assertEquals("Test Pattern One", m.title)
        assertEquals("test pattern one", m.titleSort)
        assertEquals(2021, m.year)
        assertEquals(90_000L, m.durationMs)
        assertEquals(7.4, m.rating!!, 0.001)
        assertEquals("PG", m.contentRating)
        assertTrue(JellyfinImages.isPath(m.thumb))
        assertTrue(m.thumb!!.contains(":Primary:"))
        assertTrue(m.art!!.contains(":Backdrop:"))
        assertFalse(m.isWatched)
        assertNull(m.progress)
        assertNotNull(m.addedAt)
    }

    @Test
    fun seriesCardCountsEpisodesNotSeasons() {
        val s = JellyfinParser.item(obj("item-series"))!!
        assertEquals("show", s.type)
        assertEquals(6, s.leafCount)
        assertEquals(0, s.viewedLeafCount)
        assertEquals(6, s.unwatchedCount)
        assertFalse(s.isWatched)
    }

    @Test
    fun episodeCardLinksToItsSeasonAndShow() {
        val e = JellyfinParser.item(obj("item-episode"))!!
        val seasons = JellyfinParser.seasons(fixture("show-seasons"))
        val series = JellyfinParser.item(obj("item-series"))!!
        assertEquals("episode", e.type)
        assertEquals("Test Show", e.grandparentTitle)
        assertEquals(1, e.parentIndex)
        assertEquals(1, e.index)
        assertEquals(seasons.first().ratingKey, e.parentRatingKey)
        assertEquals(series.ratingKey, e.grandparentRatingKey)
        assertTrue(e.grandparentThumb!!.startsWith("jf:${series.ratingKey}:Primary:"))
        // An episode with no backdrop of its own borrows the show's.
        assertTrue(e.art!!.startsWith("jf:${series.ratingKey}:Backdrop:"))
    }

    @Test
    fun resumeItemsCarryTheirPosition() {
        val items = JellyfinParser.items(fixture("user-items-resume"))
        assertEquals(1, items.size)
        val e = items.single()
        assertEquals(30_000L, e.viewOffsetMs)
        assertEquals(0.5f, e.progress!!, 0.01f)
        assertFalse(e.isWatched)
    }

    @Test
    fun playedItemIsWatchedWithNoResumePoint() {
        val o = obj("item-movie")
        o.getJSONObject("UserData").put("Played", true).put("PlayCount", 2).put("PlaybackPositionTicks", 123_000_000L)
        val m = JellyfinParser.item(o)!!
        assertTrue(m.isWatched)
        assertEquals(0L, m.viewOffsetMs)
        assertEquals(2, m.viewCount)
        // Marked unwatched again: a play count but not Played.
        o.getJSONObject("UserData").put("Played", false).put("PlaybackPositionTicks", 0)
        assertFalse(JellyfinParser.item(o)!!.isWatched)
    }

    @Test
    fun seasonsAndEpisodesInOrder() {
        val seasons = JellyfinParser.seasons(fixture("show-seasons"))
        assertEquals(listOf(1, 2), seasons.map { it.index })
        assertEquals("Season 1", seasons.first().title)
        assertEquals(3, seasons.first().leafCount)
        assertEquals(0, seasons.first().viewedLeafCount)
        // Seasons with no image of their own show the show's poster.
        assertNotNull(seasons.first().thumb)

        val episodes = JellyfinParser.episodes(fixture("show-episodes"))
        assertEquals(listOf(1, 2, 3), episodes.map { it.episodeIndex })
        assertEquals("Episode 1", episodes.first().title)
        assertEquals(1, episodes.first().seasonIndex)
        assertEquals(60_021L, episodes.first().durationMs)
    }

    @Test
    fun unknownTypesAreLeftOut() {
        val arr = JSONArray()
            .put(JSONObject().put("Id", "1").put("Type", "BoxSet").put("Name", "Collection"))
            .put(JSONObject().put("Id", "2").put("Type", "Movie").put("Name", "Film"))
            .put(JSONObject().put("Type", "Movie").put("Name", "No id"))
        assertEquals(listOf("2"), JellyfinParser.items(arr).map { it.ratingKey })
    }

    @Test
    fun pagesKeepTheServersTotalForAbsoluteOffsets() {
        val reply = fixture("items-movies-page")
        assertEquals(54, JellyfinParser.total(reply))
        assertEquals("Alpha Signal 1", JellyfinParser.items(reply).first().title)
        // /Items/Latest answers a bare array.
        val latest = fixture("items-latest")
        assertTrue(latest is JSONArray)
        assertEquals(4, JellyfinParser.total(latest))
        assertEquals("Zulu Signal 2", JellyfinParser.items(latest).first().title)
    }

    @Test
    fun searchKeepsMoviesAndShows() {
        val r = JellyfinParser.items(fixture("search"))
        assertEquals(listOf("movie", "movie", "show"), r.map { it.type })
    }

    @Test
    fun viewsBecomeMovieAndShowSections() {
        val sections = JellyfinParser.sections(fixture("user-views"))
        assertEquals(listOf("Movies" to "movie", "Shows" to "show"), sections.map { it.title to it.type })
        val withMusic = JSONObject().put(
            "Items", JSONArray()
                .put(JSONObject().put("Id", "a").put("Name", "Music").put("CollectionType", "music"))
                .put(JSONObject().put("Id", "b").put("Name", "Films").put("CollectionType", "movies"))
        )
        assertEquals(listOf("b"), JellyfinParser.sections(withMusic).map { it.key })
    }

    @Test
    fun movieDetails() {
        val d = JellyfinParser.details(obj("item-movie"))!!
        assertEquals("Test Pattern One", d.title)
        assertEquals("Generated for the Klex test rig", d.tagline)
        assertEquals(listOf("Documentary", "Test"), d.genres)
        assertEquals(listOf("Sam Placeholder", "Alex Fixture"), d.roles.map { it.name })
        assertEquals("Lead", d.roles.first().role)
        assertEquals(listOf("Dana Example"), d.directors.map { it.name })
        assertEquals("720", d.videoResolution)
        assertNull(d.hdrFormat)
        assertEquals("aac", d.audioCodec)
        assertEquals(2, d.audioChannels)
        assertEquals(listOf("English"), d.subtitleLanguages)
        // Critic score (as Rotten Tomatoes) first, then the community rating.
        assertEquals(listOf("critic", "audience"), d.ratings.map { it.type })
        assertEquals(8.1, d.ratings.first().value, 0.001)
        assertEquals(7.4, d.ratings[1].value, 0.001)
    }

    @Test
    fun seriesDetailsCountSeasons() {
        val d = JellyfinParser.details(obj("item-series"))!!
        assertTrue(d.isShow)
        assertEquals(2, d.childCount)
        assertEquals(6, d.leafCount)
        assertEquals(listOf("Comedy"), d.genres)
        assertEquals(listOf("Robin Sample"), d.roles.map { it.name })
    }

    @Test
    fun hdrFormatsFromVideoRangeType() {
        fun v(range: String) = JSONObject().put("VideoRangeType", range)
        assertEquals("Dolby Vision", JellyfinParser.hdrFormat(v("DOVIWithHDR10")))
        assertEquals("Dolby Vision", JellyfinParser.hdrFormat(v("DOVI")))
        assertEquals("HDR10", JellyfinParser.hdrFormat(v("HDR10Plus")))
        assertEquals("HLG", JellyfinParser.hdrFormat(v("HLG")))
        assertNull(JellyfinParser.hdrFormat(v("SDR")))
    }

    @Test
    fun resolutionTiersLikePlex() {
        assertEquals("4k", JellyfinParser.resolution(3840, 1600))
        assertEquals("1080", JellyfinParser.resolution(1920, 800))
        assertEquals("720", JellyfinParser.resolution(1280, 720))
        assertEquals("sd", JellyfinParser.resolution(720, 480))
        assertNull(JellyfinParser.resolution(null, null))
    }

    @Test
    fun playbackMetaOfAnMp4WithAnExternalSubtitle() {
        val m = JellyfinParser.playbackMeta(obj("item-movie"))
        assertEquals("mp4", m.mediaContainer)
        assertEquals("h264", m.videoCodec)
        assertEquals("aac", m.audioCodec)
        assertEquals("/Videos/${m.ratingKey}/stream", m.partKey)
        assertEquals(m.ratingKey, m.partId) // the media source id
        assertEquals(1280, m.sourceWidth)
        assertNull(m.hdrFormat)
        assertFalse(m.hasPreviewThumbs)
        val audio = m.streams.single { it.streamType == PlexStream.AUDIO }
        assertEquals("2", audio.id)
        assertEquals(2, audio.streamIndex)
        assertTrue(audio.selected)
        val sub = m.streams.single { it.streamType == PlexStream.SUBTITLE }
        assertEquals("0", sub.id)
        assertNull("an external file isn't a track inside the video", sub.streamIndex)
        assertEquals("subrip", sub.codec)
        assertEquals("eng", sub.languageCode)
        assertEquals("English", sub.language)
        assertEquals("/Videos/${m.ratingKey}/${m.partId}/Subtitles/0/0/Stream.srt", sub.key)
    }

    @Test
    fun playbackMetaOfAnHevcMkvWithAnEmbeddedSubtitle() {
        val m = JellyfinParser.playbackMeta(obj("item-movie-mkv"))
        assertEquals("mkv", m.mediaContainer)
        assertEquals("hevc", m.videoCodec)
        assertEquals("ac3", m.audioCodec)
        assertEquals(6, m.audioChannels)
        assertEquals(1080, m.sourceHeight)
        val sub = m.streams.single { it.streamType == PlexStream.SUBTITLE }
        assertEquals(2, sub.streamIndex)
        assertTrue(sub.key!!.endsWith("/Subtitles/2/0/Stream.srt"))
    }

    @Test
    fun playbackMetaOfAnEpisode() {
        val m = JellyfinParser.playbackMeta(obj("item-episode"))
        assertEquals("episode", m.type)
        assertEquals("Test Show", m.grandparentTitle)
        assertEquals("Season 1", m.parentTitle)
        assertEquals(1, m.parentIndex)
        assertEquals(1, m.index)
        assertNotNull(m.parentRatingKey)
        assertNotNull(m.grandparentRatingKey)
    }

    @Test
    fun containersAreNamedOnce() {
        assertEquals("mp4", JellyfinParser.container("mov,mp4,m4a,3gp,3g2,mj2"))
        assertEquals("mkv", JellyfinParser.container("matroska,webm"))
        assertEquals("avi", JellyfinParser.container("avi"))
        assertNull(JellyfinParser.container(null))
    }

    @Test
    fun hdrPlaybackMetaSetsTransferAndDolbyVisionProfile() {
        val o = obj("item-movie-mkv")
        val video = o.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams").getJSONObject(0)
        video.put("VideoRangeType", "HDR10")
        assertEquals("HDR10", JellyfinParser.playbackMeta(o).hdrFormat)
        video.put("VideoRangeType", "DOVI")
        val dv = JellyfinParser.playbackMeta(o)
        assertEquals("Dolby Vision", dv.hdrFormat)
        assertEquals(5, dv.doviProfile)
        video.put("DvProfile", 8)
        assertEquals(8, JellyfinParser.playbackMeta(o).doviProfile)
    }

    @Test
    fun doviProfileFromEveryVideoRangeType() {
        // Without DvProfile: the range decides (Jellyfin 10.11 names).
        val expected = mapOf(
            "SDR" to null, "HDR10" to null, "HLG" to null, "HDR10Plus" to null, "Unknown" to null,
            "DOVI" to 5,
            "DOVIWithHDR10" to 8, "DOVIWithHLG" to 8, "DOVIWithSDR" to 8, "DOVIWithHDR10Plus" to 8,
            "DOVIWithEL" to 7, "DOVIWithELHDR10Plus" to 7,
            "DOVIInvalid" to null, "DOVIWithSomethingNew" to null
        )
        expected.forEach { (range, profile) -> assertEquals(range, profile, JellyfinParser.doviProfile(range, null)) }
        assertNull(JellyfinParser.doviProfile(null, null))
        // An explicit DvProfile always wins, whatever the range says.
        expected.keys.forEach { range -> assertEquals(range, 7, JellyfinParser.doviProfile(range, 7)) }
        assertEquals(8, JellyfinParser.doviProfile("DOVIWithEL", 8))
    }

    @Test
    fun profile7InPlaybackMeta() {
        val o = obj("item-movie-mkv")
        val video = o.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams").getJSONObject(0)
        video.put("VideoRangeType", "DOVIWithEL")
        video.put("ColorTransfer", "smpte2084")
        val m = JellyfinParser.playbackMeta(o)
        assertEquals(7, m.doviProfile)
        assertEquals("Dolby Vision", m.hdrFormat)
        assertNull(m.doviBlCompatId)
        assertNull(m.doviElPresent)
        video.put("DvProfile", 7).put("DvBlSignalCompatibilityId", 6).put("ElPresentFlag", true).put("RpuPresentFlag", 1)
        val full = JellyfinParser.playbackMeta(o)
        assertEquals(7, full.doviProfile)
        assertEquals(6, full.doviBlCompatId)
        assertEquals(true, full.doviElPresent)
        assertEquals(true, full.doviRpuPresent)
        video.put("VideoRangeType", "DOVIWithELHDR10Plus").remove("DvProfile")
        assertEquals(7, JellyfinParser.playbackMeta(o).doviProfile)
    }

    @Test
    fun doviInvalidIsNotDolbyVision() {
        val o = obj("item-movie-mkv")
        val video = o.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams").getJSONObject(0)
        video.put("VideoRangeType", "DOVIInvalid").put("ColorTransfer", "smpte2084")
        val m = JellyfinParser.playbackMeta(o)
        assertNull(m.doviProfile)
        assertEquals("HDR10", m.hdrFormat)
        video.put("ColorTransfer", "bt709")
        assertNull(JellyfinParser.playbackMeta(o).hdrFormat)
    }

    @Test
    fun hdrFormatForEveryDolbyVisionRange() {
        fun v(range: String, transfer: String? = null) = JSONObject().put("VideoRangeType", range).apply { transfer?.let { put("ColorTransfer", it) } }
        listOf("DOVI", "DOVIWithHDR10", "DOVIWithHLG", "DOVIWithSDR", "DOVIWithHDR10Plus", "DOVIWithEL", "DOVIWithELHDR10Plus")
            .forEach { assertEquals(it, "Dolby Vision", JellyfinParser.hdrFormat(v(it))) }
        assertEquals("HDR10", JellyfinParser.hdrFormat(v("DOVIInvalid", "smpte2084")))
        assertNull(JellyfinParser.hdrFormat(v("DOVIInvalid", "bt709")))
        assertNull(JellyfinParser.hdrFormat(v("DOVIInvalid")))
    }

    @Test
    fun atmosFromProfileOrDisplayTitle() {
        fun a(vararg kv: Pair<String, String>) = JSONObject().put("Type", "Audio").put("Index", 1).put("Codec", "truehd").apply { kv.forEach { put(it.first, it.second) } }
        val byProfile = JellyfinParser.stream(a("Profile" to "Dolby TrueHD + Dolby Atmos", "DisplayTitle" to "English - TRUEHD - 7.1"), "item", "src")!!
        assertTrue(byProfile.atmos)
        assertTrue(JellyfinParser.stream(a("DisplayTitle" to "English - Dolby TrueHD + Dolby Atmos - 7.1 - Default"), "item", "src")!!.atmos)
        assertTrue(JellyfinParser.stream(a("Title" to "Atmos mix"), "item", "src")!!.atmos)
        assertFalse(JellyfinParser.stream(a("Profile" to "Dolby TrueHD", "DisplayTitle" to "English - TRUEHD - 7.1"), "item", "src")!!.atmos)
        // A subtitle that mentions Atmos is still not audio.
        val sub = JSONObject().put("Type", "Subtitle").put("Index", 3).put("Codec", "srt").put("DisplayTitle", "Atmos commentary")
        assertFalse(JellyfinParser.stream(sub, "item", "src")!!.atmos)
    }

    @Test
    fun detailsBadgeFlagFromDefaultAudio() {
        val o = obj("item-movie-mkv")
        val streams = o.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams")
        val audio = (0 until streams.length()).map { streams.getJSONObject(it) }.first { it.optString("Type") == "Audio" }
        assertFalse(JellyfinParser.details(o)!!.audioAtmos)
        audio.put("Profile", "Dolby Digital Plus + Dolby Atmos")
        assertTrue(JellyfinParser.details(o)!!.audioAtmos)
    }

    @Test
    fun mediaSegmentsBecomeIntroAndCreditsMarkers() {
        val markers = JellyfinParser.markers(obj("media-segments"), durationMs = 60_021L)
        // Recap is left out, as is an empty segment.
        assertEquals(listOf("intro", "credits", "credits"), markers.map { it.type })
        assertEquals(5_000L, markers[0].startMs)
        assertEquals(15_000L, markers[0].endMs)
        // A mid-show tag isn't the final credits; the one running to the end is.
        assertFalse(markers[1].final)
        assertEquals(30_000L, markers[1].startMs)
        assertTrue(markers[2].final)
        assertTrue(JellyfinParser.markers(JSONObject().put("Items", JSONArray()), 1000L).isEmpty())
    }

    @Test
    fun segmentsReachThePlaybackMeta() {
        val m = JellyfinParser.playbackMeta(obj("item-episode"), obj("media-segments"))
        assertEquals(3, m.markers.size)
        assertTrue(JellyfinParser.playbackMeta(obj("item-episode")).markers.isEmpty())
    }

    @Test
    fun chaptersEndWhereTheNextStarts() {
        val o = JSONObject().put(
            "Chapters", JSONArray()
                .put(JSONObject().put("StartPositionTicks", 600_000_000L).put("Name", "Two"))
                .put(JSONObject().put("StartPositionTicks", 0L).put("Name", "One"))
        )
        val c = JellyfinParser.chapters(o, 90_000L)
        assertEquals(listOf("One", "Two"), c.map { it.title })
        assertEquals(60_000L, c[0].endMs)
        assertEquals(90_000L, c[1].endMs)
        assertEquals(listOf(1, 2), c.map { it.index })
    }

    @Test
    fun languageNames() {
        assertEquals("English", JellyfinParser.languageName("eng"))
        assertEquals("French", JellyfinParser.languageName("fr"))
        assertNull(JellyfinParser.languageName("und"))
        assertEquals("xyz", JellyfinParser.languageName("xyz"))
    }

    @Test
    fun genresAndSignInReplies() {
        val genres = JellyfinParser.genres(JSONObject().put("Items", JSONArray().put(JSONObject().put("Id", "g1").put("Name", "Drama"))))
        assertEquals("g1", genres.single().id)
        val signIn = JellyfinAuth.parseSignIn(obj("authenticate-by-name"))
        assertEquals("example-admin", signIn.userName)
        assertEquals(32, signIn.token.length)
        val qc = JellyfinAuth.parseSignIn(obj("authenticate-quickconnect"))
        assertEquals(signIn.userId, qc.userId)
        val info = JellyfinAuth.parseServerInfo(obj("system-info-public"))
        assertEquals("Klex Test Jellyfin", info.name)
        assertEquals("10.11.11", info.version)
        assertTrue(JellyfinVersion.isSupported(info.version))
    }
}
