package com.kruxsys.klex.downloads

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fixtures in app/src/test/resources/downloads are sanitised (zeroed server id, example names). */
class DownloadRecordJsonTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("downloads/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun movieFixtureReadsEveryField() {
        val r = DownloadRecord.fromJsonText(fixture("record_movie.json"))!!
        assertEquals("0000000000000000000000000000000000000000-1001", r.id)
        assertEquals("Example Server", r.serverName)
        assertEquals("movie", r.type)
        assertFalse(r.isEpisode)
        assertNull(r.showKey)
        assertEquals(2020, r.year)
        assertEquals(6_000_000L, r.durationMs)
        assertEquals("2001", r.partId)
        assertEquals(2_300_000_000L, r.sizeBytes)
        assertEquals("1080p HEVC · EAC3 5.1", r.quality)
        assertEquals(1, r.subtitles.size)
        assertEquals("3001.srt", r.subtitles[0].file)
        assertEquals("eng", r.subtitles[0].languageCode)
        assertEquals(1_234_000L, r.resumeMs)
        assertEquals(PendingReport(1_234_000L, 6_000_000L, 1_764_000_100_000L, false), r.pendingReport)
        assertTrue(r.counted)
    }

    @Test
    fun episodeFixtureTakesDefaults() {
        val r = DownloadRecord.fromJsonText(fixture("record_episode.json"))!!
        assertTrue(r.isEpisode)
        assertEquals("Example Show", r.showTitle)
        assertEquals(1, r.seasonNumber)
        assertEquals(2, r.episodeNumber)
        assertEquals("0000000000000000000000000000000000000000/1100", r.showKey)
        assertNull(r.serverName)
        assertNull(r.poster)
        assertTrue(r.subtitles.isEmpty())
        assertNull(r.pendingReport)
        assertTrue(r.watched)
        assertFalse(r.counted)
        assertEquals(0L, r.resumeMs)
    }

    @Test
    fun roundTripIsLossless() {
        for (name in listOf("record_movie.json", "record_episode.json")) {
            val r = DownloadRecord.fromJsonText(fixture(name))!!
            val again = DownloadRecord.fromJson(JSONObject(r.toJson().toString()))
            assertEquals(r, again)
        }
    }

    @Test
    fun writesTheVersion() {
        val r = DownloadRecord.fromJsonText(fixture("record_episode.json"))!!
        assertEquals(DownloadRecord.VERSION, r.toJson().getInt("v"))
    }

    @Test
    fun missingRequiredFieldsOrBadTextGiveNull() {
        assertNull(DownloadRecord.fromJsonText("""{"id":"x","serverId":"s"}"""))
        assertNull(DownloadRecord.fromJsonText("not json"))
        assertNotNull(DownloadRecord.fromJsonText("""{"id":"x","serverId":"s","ratingKey":"1","partId":"2","partKey":"/p"}"""))
    }
}
