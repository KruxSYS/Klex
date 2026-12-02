package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.link.LinkHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JellyfinCoreTest {

    @Test
    fun authHeaderHasEveryFieldQuotedAndTheTokenOnlyWhenGiven() {
        val h = JellyfinAuthHeader.build("SHIELD Android TV", "abc-123", "2.5.0")
        assertEquals("MediaBrowser Client=\"Klex\", Device=\"SHIELD%20Android%20TV\", DeviceId=\"abc-123\", Version=\"2.5.0\"", h)
        val withToken = JellyfinAuthHeader.build("TV", "id", "2.5.0", "tok")
        assertTrue(withToken.endsWith(", Token=\"tok\""))
        assertFalse(JellyfinAuthHeader.build("TV", "id", "2.5.0", "").contains("Token"))
    }

    @Test
    fun authHeaderEncodesQuotesAndCommasSoTheyCantBreakIt() {
        val h = JellyfinAuthHeader.build("Bob's \"TV\", den", "id", "1")
        assertTrue(h.contains("Device=\"Bob%27s%20%22TV%22%2C%20den\""))
        assertEquals(8, h.count { it == '"' }) // 4 fields (no token), each quoted once
        assertTrue(JellyfinAuthHeader.build("", "id", "1").contains("Device=\"Android\""))
    }

    @Test
    fun urlNormalisingAcceptsHostPortAndFullUrls() {
        assertEquals("http://jellyfin.example.com:8096", JellyfinUrl.normalise("jellyfin.example.com"))
        assertEquals("http://192.0.2.5:8920", JellyfinUrl.normalise(" 192.0.2.5:8920 "))
        assertEquals("https://media.example.com", JellyfinUrl.normalise("https://media.example.com/"))
        assertEquals("https://media.example.com/jellyfin", JellyfinUrl.normalise("https://media.example.com/jellyfin/web/index.html"))
        assertEquals("http://media.example.com:8096", JellyfinUrl.normalise("http://media.example.com:8096/web/#/home.html"))
        assertEquals("HTTP scheme case", "http://example.com:80", JellyfinUrl.normalise("HTTP://example.com:80"))
        assertEquals("http://[2001:db8::1]:8096", JellyfinUrl.normalise("http://[2001:db8::1]:8096"))
    }

    @Test
    fun urlNormalisingRefusesWhatIsntAnAddress() {
        assertNull(JellyfinUrl.normalise(""))
        assertNull(JellyfinUrl.normalise(null))
        assertNull(JellyfinUrl.normalise("ftp://example.com"))
        assertNull(JellyfinUrl.normalise("my server"))
        assertNull(JellyfinUrl.normalise("http://user:pw@example.com"))
        assertNull(JellyfinUrl.normalise("http://"))
    }

    @Test
    fun quickConnectPageIsInTheWebUi() {
        assertEquals("http://example.com:8096/web/#/quickconnect", JellyfinUrl.quickConnectPage("http://example.com:8096/"))
    }

    @Test
    fun versionCheckNeeds1010OrLater() {
        assertTrue(JellyfinVersion.isSupported("10.10.0"))
        assertTrue(JellyfinVersion.isSupported("10.10.7"))
        assertTrue(JellyfinVersion.isSupported("10.11.11"))
        assertTrue(JellyfinVersion.isSupported("12.4.0"))
        assertTrue(JellyfinVersion.isSupported("10.11.0-rc2"))
        assertFalse(JellyfinVersion.isSupported("10.9.11"))
        assertFalse(JellyfinVersion.isSupported("10.8.13"))
        assertFalse(JellyfinVersion.isSupported("4.7.0")) // an Emby-style number
        assertFalse(JellyfinVersion.isSupported(""))
        assertFalse(JellyfinVersion.isSupported(null))
        assertEquals(listOf(10, 11, 0), JellyfinVersion.parse("10.11"))
    }

    @Test
    fun versionProblemIsWordedForTheUser() {
        assertNull(JellyfinVersion.problem("10.10.7"))
        assertEquals("Jellyfin 10.9.11 is too old. Klex needs Jellyfin 10.10 or later.", JellyfinVersion.problem("10.9.11"))
        assertEquals("This doesn't look like a Jellyfin server.", JellyfinVersion.problem("banana"))
    }

    @Test
    fun ticksAreHundredNanoseconds() {
        assertEquals(90_000L, JellyfinTicks.toMs(900_000_000L))
        assertEquals(300_000_000L, JellyfinTicks.fromMs(30_000L))
        assertEquals(0L, JellyfinTicks.fromMs(-5L))
        assertNull(JellyfinTicks.toMs(null))
        assertEquals(1234L, JellyfinTicks.toMs(JellyfinTicks.fromMs(1234L)))
    }

    @Test
    fun imagePathsBecomeTokenFreeResizedUrls() {
        val path = JellyfinImages.path("0000000000000000000000000000000a", "Primary", "tag1")
        assertEquals("jf:0000000000000000000000000000000a:Primary:tag1", path)
        assertEquals(
            "http://example.com:8096/Items/0000000000000000000000000000000a/Images/Primary?tag=tag1&fillWidth=300&fillHeight=450&quality=90",
            JellyfinImages.url("http://example.com:8096/", path, 300, 450)
        )
        assertNull(JellyfinImages.path("id", "Primary", null))
        assertNull(JellyfinImages.url("http://example.com", "/library/metadata/1/thumb/2", 1, 1))
        assertNull(JellyfinImages.url("http://example.com", "jf:broken", 1, 1))
        assertFalse(JellyfinImages.url("http://example.com", path, 1, 1)!!.contains("ApiKey", ignoreCase = true))
    }

    @Test
    fun tokensInJellyfinUrlsAreRedactedInLogs() {
        assertEquals(
            "http://example.com/videos/1/master.m3u8?MediaSourceId=2&ApiKey=***&x=1",
            LinkHttp.redactUrl("http://example.com/videos/1/master.m3u8?MediaSourceId=2&ApiKey=secret123&x=1")
        )
        assertEquals("http://example.com/a?api_key=***", LinkHttp.redactUrl("http://example.com/a?api_key=secret123"))
    }
}
