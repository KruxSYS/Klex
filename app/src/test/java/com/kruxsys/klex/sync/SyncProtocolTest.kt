package com.kruxsys.klex.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncProtocolTest {

    @Test
    fun extractRatingKey_allWireShapes() {
        assertEquals("11", SyncProtocol.extractRatingKey(JSONObject("""{"media":{"plex":{"ratingKey":"11"}}}""")))
        assertEquals("12", SyncProtocol.extractRatingKey(JSONObject("""{"media":{"ratingKey":12}}""")))
        assertEquals("13", SyncProtocol.extractRatingKey(JSONObject("""{"ratingKey":"13","media":{}}""")))
        assertEquals("14", SyncProtocol.extractRatingKey(JSONObject("""{"media":{"id":14}}""")))
        assertEquals("15", SyncProtocol.extractRatingKey(JSONObject("""{"media":{"id":"plex:15"}}""")))
    }

    @Test
    fun extractRatingKey_refusesAnythingButAPlainId() {
        for (bad in listOf("../sections/all/refresh?force=1&x=", "1/children", "1?x=2", "1#a", "a b", "%2e%2e", "1".repeat(65))) {
            assertNull(bad, SyncProtocol.extractRatingKey(JSONObject().put("media", JSONObject().put("ratingKey", bad))))
            assertNull(bad, SyncProtocol.extractRatingKey(JSONObject().put("media", JSONObject().put("plex", JSONObject().put("ratingKey", bad)))))
            assertNull(bad, SyncProtocol.extractRatingKey(JSONObject().put("ratingKey", bad)))
        }
        val jellyfin = "0f".repeat(16)
        assertEquals(jellyfin, SyncProtocol.extractRatingKey(JSONObject("""{"media":{"ratingKey":"$jellyfin"}}""")))
    }

    @Test
    fun extractRatingKey_nonNumericOrNullIsAbsent() {
        assertNull(SyncProtocol.extractRatingKey(JSONObject("""{"media":{"id":"some-title"}}""")))
        assertNull(SyncProtocol.extractRatingKey(JSONObject("""{"media":null}""")))
        assertNull(SyncProtocol.extractRatingKey(JSONObject("""{"media":{"ratingKey":null}}""")))
    }

    @Test
    fun parsePeers_readsRows() {
        val msg = JSONObject("""{"peers":[
            {"id":"a","name":"Living room","role":"host","posMs":1000,"bufferedMs":5000,"playbackState":"playing","playing":true},
            {"id":"b","name":"Phone","role":"client","posMs":-5,"playbackState":"buffering"}
        ]}""")
        val rows = SyncProtocol.parsePeers(msg)
        assertEquals(2, rows.size)
        assertEquals("Living room", rows[0].name)
        assertEquals("host", rows[0].role)
        assertEquals(0L, rows[1].posMs)
        assertEquals("buffering", rows[1].playbackState)
    }

    /** Regression: a JSON null name was shown as "null". */
    @Test
    fun parsePeers_nullFieldsUseFallbacks() {
        val msg = JSONObject("""{"peers":[
            {"id":"a","name":null,"role":"host"},
            {"id":"b","name":null,"role":null,"playbackState":null},
            {"id":null,"name":"ghost"}
        ]}""")
        val rows = SyncProtocol.parsePeers(msg)
        assertEquals(2, rows.size)
        assertEquals("Host", rows[0].name)
        assertEquals("Client", rows[1].name)
        assertEquals("client", rows[1].role)
        assertEquals("unknown", rows[1].playbackState)
    }

    @Test
    fun parseHosts_skipsKeylessRoomsAndComputesRemaining() {
        val msg = JSONObject("""{"serverTime":10000,"hosts":[
            {"key":null,"hostName":"hidden"},
            {"key":"ABCD","hostName":"Movies","isAutoHost":true,"playing":true,"posMs":1000,"updatedAt":8000,
             "media":{"title":"Film","duration":60000},"channel":{"group":"Movies","order":2}}
        ]}""")
        val rows = SyncProtocol.parseHosts(msg)
        assertEquals(1, rows.size)
        assertEquals("ABCD", rows[0].key)
        assertEquals(60000L - 1000L - 2000L, rows[0].remainingMs)
        assertEquals(2, rows[0].channelOrder)
    }
}
