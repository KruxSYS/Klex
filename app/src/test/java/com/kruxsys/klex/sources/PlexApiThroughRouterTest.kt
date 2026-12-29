package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * The calls only Plex has, made through the [SourceRouter] the app hands out (2.7.3). From 2.7.0 they were
 * reached with `api as? PlexApi`, which is null for the router: no download could start.
 */
class PlexApiThroughRouterTest {

    /** A tiny Plex server on loopback: remembers each request line and token, answers 200 with [BODY]. */
    private val requests = CopyOnWriteArrayList<String>()
    private val socket = ServerSocket(0, 5, InetAddress.getLoopbackAddress())
    private val accept = thread(isDaemon = true) {
        while (!socket.isClosed) {
            val s = runCatching { socket.accept() }.getOrNull() ?: break
            s.use {
                val lines = generateSequence(it.getInputStream().bufferedReader()::readLine).takeWhile(String::isNotEmpty).toList()
                val token = lines.firstOrNull { l -> l.startsWith("X-Plex-Token:", ignoreCase = true) }?.substringAfter(':')?.trim()
                requests += "${lines.first().substringBeforeLast(' ')} token=$token"
                it.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${BODY.length}\r\nConnection: close\r\n\r\n$BODY".toByteArray())
            }
        }
    }

    @After fun tearDown() {
        socket.close()
        accept.join(2_000)
    }

    private val plexServer = PlexServer(
        "Home", "plexsrv", "http://127.0.0.1:${socket.localPort}", listOf("http://127.0.0.1:${socket.localPort}"), "server-token", kind = Backend.PLEX
    )

    /** What the activity gives the screens and the player: the router, with Plex registered as it does it. */
    private fun router(plex: PlexApi): LibraryApi = SourceRouter().apply {
        this.plex = plex
        register(plexServer, plex)
    }

    @Test fun aDownloadsMetadataIsReadThroughTheRouter() {
        val plex = PlexApi("account-token", "client-1")
        val api = router(plex).plexApiFor(plexServer)
        assertSame(plex, api)
        assertEquals(BODY, api!!.fetchPlaybackMetaXml(plexServer.baseUrl, plexServer.accessToken, "42"))
        assertEquals(listOf("GET /library/metadata/42?includeMarkers=1&includeChapters=1 token=server-token"), requests)
    }

    @Test fun plexIsFoundAtAnotherAddressAndWithoutARouter() {
        val plex = PlexApi("account-token", "client-1")
        assertSame(plex, router(plex).plexApiFor(plexServer.copy(baseUrl = "https://a.plex.direct:32400")))
        val alone: LibraryApi = plex
        assertSame(plex, alone.plexApiFor(plexServer))
    }

    @Test fun jellyfinHasNoPlexApi() {
        val jf = PlexServer("Jelly", "jf:a", "http://jf.example:8096", listOf("http://jf.example:8096"), "t", kind = Backend.JELLYFIN)
        assertNull(router(PlexApi("account-token", "client-1")).plexApiFor(jf))
    }

    /** A converted stream's track selection (PartSelection): only the tracks that change are named. */
    @Test fun theTrackSelectionReachesPlexThroughTheRouter() {
        val api = router(PlexApi("account-token", "client-1")).plexApiFor(plexServer)!!
        api.setPartStreams(plexServer.baseUrl, plexServer.accessToken, "6", "13", "0")
        api.setPartStreams(plexServer.baseUrl, plexServer.accessToken, "6", null, "0")
        assertEquals(
            listOf(
                "PUT /library/parts/6?allParts=1&audioStreamID=13&subtitleStreamID=0 token=server-token",
                "PUT /library/parts/6?allParts=1&subtitleStreamID=0 token=server-token"
            ),
            requests
        )
    }

    /** Playback waits for the selection, so a server that doesn't answer may only hold it up briefly. */
    @Test fun aSilentServerDoesNotHoldPlaybackUp() {
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { silent ->
            val api = PlexApi("account-token", "client-1")
            val started = System.nanoTime()
            assertThrows(IOException::class.java) { api.setPartStreams("http://127.0.0.1:${silent.localPort}", "t", "6", "13", "0", timeoutMs = 300L) }
            assertTrue(System.nanoTime() - started < 2_500_000_000L)
        }
    }

    /** The compiler accepts the cast, so the source is checked: only [plexApiFor] and the router may do it. */
    @Test fun nothingCastsTheSharedApiToPlex() {
        val root = File("src/main/java")
        assertTrue(root.isDirectory)
        val casts = root.walkTopDown().filter { it.extension == "kt" && it.name != "SourceRouter.kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, l -> "${f.name}:${i + 1}".takeIf { CAST.containsMatchIn(l) } } }.toList()
        assertEquals(emptyList<String>(), casts)
    }

    private companion object {
        const val BODY = "<MediaContainer size=\"1\"/>"
        val CAST = Regex("""\bapi as\?? (com\.kruxsys\.klex\.)?PlexApi\b""")
    }
}
