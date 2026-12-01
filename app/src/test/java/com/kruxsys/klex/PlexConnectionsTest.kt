package com.kruxsys.klex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlexConnectionsTest {

    private fun conn(uri: String, local: Boolean = false, relay: Boolean = false, address: String = "", port: Int? = 32400) =
        PlexConnection(uri, address, port, local, relay, ipv6 = false)

    private val lanHttps = conn("https://192-168-1-20.abc.plex.direct:32400", local = true, address = "192.168.1.20")
    private val lanHttp = conn("http://192.168.1.20:32400", local = true, address = "192.168.1.20")
    private val wanHttps = conn("https://203-0-113-7.abc.plex.direct:32400", address = "203.0.113.7")
    private val relay = conn("https://203-0-113-99.abc.plex.direct:8443", relay = true, address = "203.0.113.99", port = 8443)
    private val all = listOf(wanHttps, lanHttp, relay, lanHttps)

    @Test fun parseReadsAttributesAndRejectsOtherSchemes() {
        val attrs = mapOf("uri" to "https://h.plex.direct:32400/", "address" to "10.0.0.2", "port" to "32400", "local" to "1", "relay" to "0")
        val c = PlexConnections.parse { attrs[it] }!!
        assertEquals("https://h.plex.direct:32400", c.uri)
        assertTrue(c.local)
        assertFalse(c.relay)
        assertTrue(c.secure)
        assertEquals(32400, c.port)
        assertNull(PlexConnections.parse { if (it == "uri") "ftp://x" else null })
        assertNull(PlexConnections.parse { null })
    }

    @Test fun secureOnlyDropsHttpAndOrdersDirectBeforeRelay() {
        val list = PlexConnections.allowed(all, secureOnly = true)
        assertEquals(listOf(lanHttps, wanHttps, relay), list)
    }

    @Test fun httpAllowedComesAfterEverySecureConnection() {
        val list = PlexConnections.allowed(all, secureOnly = false)
        assertEquals(listOf(lanHttps, wanHttps, relay, lanHttp), list)
    }

    @Test fun pinIsTheOnlyCandidate() {
        val policy = ConnectionPolicy(pins = mapOf("srv" to wanHttps.uri + "/"))
        assertEquals(listOf(wanHttps), PlexConnections.candidates("srv", all, policy))
        // Another server isn't affected.
        assertEquals(3, PlexConnections.candidates("other", all, policy).size)
    }

    @Test fun pinGoneOrRuledOutFallsBackToAutomatic() {
        val gone = ConnectionPolicy(pins = mapOf("srv" to "https://old.plex.direct:32400"))
        assertNull(PlexConnections.activePin("srv", all, gone))
        assertEquals(3, PlexConnections.candidates("srv", all, gone).size)
        // An http pin while secure-only is on is ignored, not used.
        val httpPin = ConnectionPolicy(secureOnly = true, pins = mapOf("srv" to lanHttp.uri))
        assertNull(PlexConnections.activePin("srv", all, httpPin))
        assertFalse(PlexConnections.candidates("srv", all, httpPin).contains(lanHttp))
        // ...and used once it is off.
        assertEquals(listOf(lanHttp), PlexConnections.candidates("srv", all, httpPin.copy(secureOnly = false)))
    }

    @Test fun httpOnlyServerIsBlockedBySecureOnly() {
        val only = listOf(lanHttp)
        assertTrue(PlexConnections.blockedBySecureOnly(only, ConnectionPolicy()))
        assertTrue(PlexConnections.candidates("srv", only, ConnectionPolicy()).isEmpty())
        assertFalse(PlexConnections.blockedBySecureOnly(only, ConnectionPolicy(secureOnly = false)))
        assertFalse(PlexConnections.blockedBySecureOnly(emptyList(), ConnectionPolicy()))
    }

    @Test fun applyKeepsTheAddressInUseWhenStillAllowed() {
        val server = PlexServer("Home", "srv", wanHttps.uri, emptyList(), "t", all)
        val auto = PlexConnections.apply(server, ConnectionPolicy())!!
        assertEquals(wanHttps.uri, auto.baseUrl)
        assertEquals(listOf(lanHttps.uri, wanHttps.uri, relay.uri), auto.candidates)

        val onHttp = server.copy(baseUrl = lanHttp.uri)
        assertEquals(lanHttps.uri, PlexConnections.apply(onHttp, ConnectionPolicy())!!.baseUrl)

        val pinned = PlexConnections.apply(server, ConnectionPolicy(pins = mapOf("srv" to relay.uri)))!!
        assertEquals(relay.uri, pinned.baseUrl)
        assertEquals(listOf(relay.uri), pinned.candidates)

        assertNull(PlexConnections.apply(server.copy(connections = listOf(lanHttp), baseUrl = lanHttp.uri), ConnectionPolicy()))
    }

    @Test fun labels() {
        assertEquals("Local · 192.168.1.20:32400", PlexConnections.label(lanHttps))
        assertEquals("Remote · 203.0.113.7:32400", PlexConnections.label(wanHttps))
        assertEquals("Plex Relay", PlexConnections.label(relay))
        assertEquals("Remote · [2001:db8::1]:32400", PlexConnections.label(conn("https://x.plex.direct:32400", address = "2001:db8::1")))
        assertEquals("Local · 10.0.0.5:32400", PlexConnections.label(conn("http://10.0.0.5:32400", local = true, port = null)))
        assertTrue(PlexConnections.detail(lanHttp).startsWith("Not encrypted"))
        assertTrue(PlexConnections.detail(relay).contains("limited speed"))
    }

    @Test fun raceWaitsForBetterRankedProbes() {
        val race = PlexConnections.Race(listOf("https-wan" to 0, "relay" to 1, "http-lan" to 2))
        assertNull(race.result("http-lan", ok = true)) // https still in flight
        assertNull(race.result("relay", ok = true))
        assertEquals("relay", race.result("https-wan", ok = false))
    }

    @Test fun raceTakesBestRankAtOnce() {
        val race = PlexConnections.Race(listOf("a" to 0, "b" to 0, "c" to 2))
        assertEquals("b", race.result("b", ok = true))
    }

    @Test fun raceFinishGivesBestAnswered() {
        val race = PlexConnections.Race(listOf("a" to 0, "b" to 2, "c" to 3))
        assertNull(race.result("c", ok = true))
        assertNull(race.result("b", ok = true))
        assertEquals("b", race.finish())
        assertNull(PlexConnections.Race(listOf("a" to 0)).finish())
    }

    @Test fun raceAllFailed() {
        val race = PlexConnections.Race(listOf("a" to 0, "b" to 1))
        assertNull(race.result("a", ok = false))
        assertNull(race.result("b", ok = false))
        assertNull(race.finish())
    }
}
