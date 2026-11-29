package com.kruxsys.klex.downloads

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DownloadUrlsTest {
    private val server = "0000000000000000000000000000000000000000"

    @Test
    fun idsAreFileSafe() {
        assertEquals("$server-1001", DownloadUrls.idFor(server, "1001"))
        assertEquals("a_b-c_d", DownloadUrls.idFor("a/b", "c:d"))
    }

    @Test
    fun requestUriHasNoHostOrToken() {
        val uri = DownloadUrls.requestUri(server, "/library/parts/2001/1600000000/file.mkv")
        assertEquals("klex://$server/library/parts/2001/1600000000/file.mkv?download=1", uri)
        assertEquals(server, DownloadUrls.serverIdOf(uri))
        assertFalse(uri.contains("Token", ignoreCase = true))
    }

    @Test
    fun requestUriKeepsAnExistingQuery() {
        assertEquals("klex://s/p?x=1&download=1", DownloadUrls.requestUri("s", "p?x=1"))
    }

    @Test
    fun resolvesToTheCurrentAddress() {
        val uri = DownloadUrls.requestUri(server, "/library/parts/2001/1600000000/file.mkv")
        assertEquals(
            "https://plex.example.com:32400/library/parts/2001/1600000000/file.mkv?download=1",
            DownloadUrls.resolve(uri, "https://plex.example.com:32400/")
        )
        assertEquals(
            "http://192.0.2.10:32400/library/parts/2001/1600000000/file.mkv?download=1",
            DownloadUrls.resolve(uri, "http://192.0.2.10:32400")
        )
    }

    @Test
    fun otherUrisAreNotResolved() {
        assertNull(DownloadUrls.serverIdOf("https://plex.example.com/library/parts/1/file.mkv"))
        assertNull(DownloadUrls.resolve("file:///x", "https://plex.example.com"))
    }

    @Test
    fun itemFolders() {
        val root = File("/data/example/downloads")
        assertEquals(File("/data/example/downloads/items/abc"), DownloadUrls.itemDir(root, "abc"))
        assertEquals(File("/data/example/downloads/media"), DownloadUrls.mediaDir(root))
        assertEquals("3001.srt", DownloadUrls.subtitleFileName("3001", "SRT"))
    }

    // ---------------- storage root ----------------

    private val ext = File("/storage/emulated/0/Android/data/com.kruxsys.klex/files")
    private val files = File("/data/user/0/com.kruxsys.klex/files")
    private val cache = File("/data/user/0/com.kruxsys.klex/cache")
    private val extCache = File("/storage/emulated/0/Android/data/com.kruxsys.klex/cache")

    @Test
    fun externalWhenMountedWithRoom() {
        val root = DownloadPaths.chooseRoot(ext, true, 5_000_000_000L, files, listOf(cache, extCache))
        assertEquals(File(ext, "downloads"), root)
    }

    @Test
    fun internalWhenExternalIsMissingFullOrUnmounted() {
        val expected = File(files, "downloads")
        assertEquals(expected, DownloadPaths.chooseRoot(null, true, 5_000_000_000L, files, listOf(cache)))
        assertEquals(expected, DownloadPaths.chooseRoot(ext, false, 5_000_000_000L, files, listOf(cache)))
        assertEquals(expected, DownloadPaths.chooseRoot(ext, true, 10_000_000L, files, listOf(cache)))
    }

    @Test
    fun neverUnderTheCacheFolder() {
        // Settings > Clear cache empties cacheDir: a root inside it would lose every download.
        val sneaky = File(cache, "ext")
        val root = DownloadPaths.chooseRoot(sneaky, true, 5_000_000_000L, files, listOf(cache))
        assertEquals(File(files, "downloads"), root)
        for (c in listOf(cache, extCache)) assertFalse(DownloadPaths.isInside(root, c))
    }

    @Test(expected = IllegalStateException::class)
    fun failsRatherThanUseTheCache() {
        DownloadPaths.chooseRoot(null, false, 0L, File(cache, "files"), listOf(cache))
    }

    @Test
    fun insideIsPathAware() {
        assertTrue(DownloadPaths.isInside(File("/a/b/c"), File("/a/b")))
        assertTrue(DownloadPaths.isInside(File("/a/b"), File("/a/b")))
        assertFalse(DownloadPaths.isInside(File("/a/bc"), File("/a/b")))
        assertTrue(DownloadPaths.isInside(File("/a/b/../b/c"), File("/a/b")))
    }
}
