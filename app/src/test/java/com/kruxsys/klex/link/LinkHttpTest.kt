package com.kruxsys.klex.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LinkHttpTest {

    private val api = listOf("/api/v1")

    @Test
    fun baseUrlGetsSchemeAndLosesSlashesAndApiSuffix() {
        assertEquals("https://seerr.example.com", LinkHttp.normaliseBaseUrl("seerr.example.com", api))
        assertEquals("https://seerr.example.com", LinkHttp.normaliseBaseUrl("  https://seerr.example.com/ ", api))
        assertEquals("http://203.0.113.5:5055", LinkHttp.normaliseBaseUrl("http://203.0.113.5:5055/api/v1/", api))
        assertEquals("https://example.com/seerr", LinkHttp.normaliseBaseUrl("https://example.com/seerr/api/v1", api))
        assertEquals("http://host:8181", LinkHttp.normaliseBaseUrl("HTTP://host:8181/api/v2?apikey=x", listOf("/api/v2")))
    }

    @Test
    fun badBaseUrlsAreRejected() {
        assertNull(LinkHttp.normaliseBaseUrl("", api))
        assertNull(LinkHttp.normaliseBaseUrl(null, api))
        assertNull(LinkHttp.normaliseBaseUrl("ftp://host", api))
        assertNull(LinkHttp.normaliseBaseUrl("https://", api))
        assertNull(LinkHttp.normaliseBaseUrl("my server", api))
        assertNull(LinkHttp.normaliseBaseUrl("javascript://alert(1)", api))
    }

    @Test
    fun codesUseTheUnambiguousAlphabet() {
        val code = LinkHttp.newCode(Random(42))
        assertEquals(LinkHttp.CODE_LENGTH, code.length)
        assertTrue(code.all { it in LinkHttp.CODE_ALPHABET })
        assertFalse(LinkHttp.CODE_ALPHABET.any { it in "01OIL" })
    }

    @Test
    fun codeMatchIsExactButCaseInsensitive() {
        assertTrue(LinkHttp.codeMatches("AB12CD", "AB12CD"))
        assertTrue(LinkHttp.codeMatches("AB12CD", " ab12cd "))
        assertFalse(LinkHttp.codeMatches("AB12CD", "AB12C"))
        assertFalse(LinkHttp.codeMatches("AB12CD", "AB12CE"))
        assertFalse(LinkHttp.codeMatches("AB12CD", null))
        assertFalse(LinkHttp.codeMatches("AB12CD", ""))
    }

    @Test
    fun requestLineIsParsed() {
        val r = LinkHttp.parseRequestLine("GET /link?c=AB12CD HTTP/1.1")!!
        assertEquals("GET", r.method)
        assertEquals("/link", r.path)
        assertEquals("AB12CD", r.query["c"])
        assertEquals("/", LinkHttp.parseRequestLine("POST / HTTP/1.0")!!.path)
    }

    @Test
    fun junkRequestLinesAreRejected() {
        assertNull(LinkHttp.parseRequestLine(null))
        assertNull(LinkHttp.parseRequestLine(""))
        assertNull(LinkHttp.parseRequestLine("GET /link"))
        assertNull(LinkHttp.parseRequestLine("GET link HTTP/1.1"))
        assertNull(LinkHttp.parseRequestLine("GET /link HTTP/2"))
        assertNull(LinkHttp.parseRequestLine("\u0016\u0003\u0001 /x HTTP/1.1"))
    }

    @Test
    fun formDecodingKeepsTheFirstValue() {
        val f = LinkHttp.parseForm("c=AB12CD&url=https%3A%2F%2Fseerr.example.com&key=a+b%2Bc&url=second&empty=&=x")
        assertEquals("AB12CD", f["c"])
        assertEquals("https://seerr.example.com", f["url"])
        assertEquals("a b+c", f["key"])
        assertEquals("", f["empty"])
        assertFalse(f.containsKey(""))
        assertTrue(LinkHttp.parseForm("").isEmpty())
        // A broken escape drops that pair only.
        assertEquals(mapOf("ok" to "1"), LinkHttp.parseForm("bad=%zz&ok=1"))
    }

    @Test
    fun headersAreLowerCased() {
        val h = LinkHttp.parseHeaders(listOf("Content-Length: 12", "Host: 203.0.113.2:4000", "junk"))
        assertEquals("12", h["content-length"])
        assertEquals("203.0.113.2:4000", h["host"])
        assertEquals(2, h.size)
    }

    @Test
    fun htmlIsEscaped() {
        assertEquals("&lt;b a=&quot;1&quot;&gt;&amp;&#39;", LinkHttp.htmlEscape("<b a=\"1\">&'"))
    }

    @Test
    fun secretsAreRedactedFromUrls() {
        assertEquals(
            "https://t.example.com/api/v2?apikey=***&cmd=get_activity",
            LinkHttp.redactUrl("https://t.example.com/api/v2?apikey=0123456789abcdef&cmd=get_activity")
        )
        assertEquals("https://p.example.com/x?a=1&X-Plex-Token=***", LinkHttp.redactUrl("https://p.example.com/x?a=1&X-Plex-Token=abc"))
        assertEquals("https://p.example.com/x", LinkHttp.redactUrl("https://p.example.com/x"))
    }

    @Test
    fun linkedAsNamesTheHost() {
        assertEquals("Alex @ seerr.example.com", LinkHttp.linkedAs("Alex", "https://seerr.example.com"))
        assertEquals("linked @ 203.0.113.5:8181", LinkHttp.linkedAs(" ", "http://203.0.113.5:8181/tautulli"))
    }
}
