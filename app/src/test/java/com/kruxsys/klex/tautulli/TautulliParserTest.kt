package com.kruxsys.klex.tautulli

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TautulliParserTest {

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("tautulli/$name")?.bufferedReader()?.readText() ?: error("missing fixture $name")

    @Test
    fun activityReadsRawFieldsAndStringNumbers() {
        val data = TautulliParser.unwrap(200, fixture("get_activity.json")) as JSONObject
        val a = TautulliParser.parseDirectActivity(data, received = 1_000L)
        assertEquals(2, a.streamCount)
        assertEquals(1, a.directPlay)
        assertEquals(1, a.transcode)
        assertEquals(24300, a.totalBandwidthKbps)

        val s = a.sessions[0]
        assertEquals("Alex", s.user)
        assertEquals(1000001L, s.userId)
        assertEquals("test-client-machine-id", s.machineId)
        assertEquals("5001", s.ratingKey)
        assertEquals("4999", s.grandparentRatingKey)
        assertEquals(1, s.season)
        assertEquals(1, s.episode)
        assertEquals(754_000L, s.viewOffsetMs)
        assertEquals(2_580_000L, s.durationMs)
        assertEquals("1080p", s.resolution)
        assertEquals(8300, s.bandwidthKbps)
        assertFalse(s.live)
        assertTrue(s.isPlaying)
        assertEquals(1_000L, s.receivedAtElapsed)

        val m = a.sessions[1]
        assertEquals("sam", m.user)              // empty friendly_name falls back to user
        assertEquals(1000002L, m.userId)         // user_id as a string
        assertEquals(6_000_000L, m.durationMs)   // stream_duration when duration is missing
        assertTrue(m.live)                       // "1"
        assertEquals("720", m.resolution)
        assertEquals("paused", m.state)
    }

    @Test
    fun historyReadsWatchedStatusAndDate() {
        val data = TautulliParser.unwrap(200, fixture("get_history.json")) as JSONObject
        val h = TautulliParser.parseDirectHistory(data)
        assertEquals(2, h.size)
        assertEquals("Alex", h[0].user)
        assertEquals("5002", h[0].ratingKey)     // a number becomes the key string
        assertEquals(2, h[0].episode)
        assertEquals(1_767_225_600L, h[0].startedSec)
        assertTrue(h[0].watched)
        assertEquals(1_767_139_200L, h[1].startedSec)   // "date" when "started" is missing
        assertFalse(h[1].watched)                       // 0.5 isn't watched
        assertEquals(40, h[1].percentComplete)
    }

    @Test
    fun homeStatsKeepTitleListsWithKeysInOrder() {
        val data = TautulliParser.unwrap(200, fixture("get_home_stats.json")) as JSONArray
        val stats = TautulliParser.parseHomeStats(data)
        assertEquals(listOf("Example Movie", "Example Show"), stats.map { it.title })
        val show = stats[1]
        assertEquals("top_tv", show.listId)
        assertEquals("show", show.mediaType)
        assertEquals("4999", show.ratingKey)
        assertEquals("/library/metadata/4999/thumb/1", show.thumb)
        assertEquals(12, show.plays)
        assertEquals(2, show.users)
        assertEquals("movie", stats[0].mediaType)
        assertEquals(1, stats[0].users)
    }

    @Test
    fun serverInfoGivesIdAndName() {
        val data = TautulliParser.unwrap(200, fixture("get_server_info.json")) as JSONObject
        val (id, name) = TautulliParser.parseServerInfo(data)
        assertEquals("0000000000000000000000000000000000000000", id)
        assertEquals("Example Server", name)
        assertEquals(null to null, TautulliParser.parseServerInfo(null))
    }

    @Test
    fun badKeyIsAn401WithPlainWords() {
        try {
            TautulliParser.unwrap(200, fixture("error_apikey.json"))
            fail("expected an exception")
        } catch (e: TautulliException) {
            assertEquals(401, e.code)
            assertEquals("Tautulli refused that API key.", e.message)
        }
    }

    @Test
    fun nonTautulliRepliesSaySo() {
        for (body in listOf("<html>login</html>", "{\"other\":1}")) {
            try {
                TautulliParser.unwrap(200, body)
                fail("expected an exception for $body")
            } catch (e: TautulliException) {
                assertTrue(e.message!!.contains("not like Tautulli"))
            }
        }
    }

    @Test
    fun proxyReplyKeepsItsShape() {
        val r = TautulliParser.parseProxyReply(200, fixture("proxy_reply.json"), received = 5L)
        assertEquals("0000000000000000000000000000000000000000", r.serverId)
        assertEquals("Example Server", r.serverName)
        assertEquals(1000001L, r.callerId)
        val s = r.activity!!.sessions.single()
        assertEquals(754_000L, s.viewOffsetMs)
        assertEquals(1, s.season)
        assertEquals(8300, s.bandwidthKbps)
        assertEquals("Sam", r.history!!.single().user)
        assertEquals("6001", r.stats!!.single().ratingKey)
    }

    @Test
    fun proxyErrorsCarryTheirMessage() {
        try {
            TautulliParser.parseProxyReply(403, "{\"ok\":false,\"error\":\"Not a user of this server\"}", 0L)
            fail("expected an exception")
        } catch (e: TautulliException) {
            assertEquals(403, e.code)
            assertEquals("Not a user of this server", e.message)
        }
        val missing = runCatching { TautulliParser.parseProxyReply(200, "not json", 0L) }.exceptionOrNull()
        assertTrue(missing is TautulliException)
        assertNull(TautulliParser.unwrap(200, "{\"response\":{\"result\":\"success\",\"data\":null}}"))
    }
}
