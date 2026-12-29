package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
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

    private companion object {
        const val BODY = "<MediaContainer size=\"1\"/>"
    }
}
