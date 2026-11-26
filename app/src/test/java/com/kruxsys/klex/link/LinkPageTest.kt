package com.kruxsys.klex.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkPageTest {

    private val spec = LinkSpec(
        service = LinkService.SEERR,
        title = "Link Seerr",
        intro = "Your server <here>",
        methods = listOf(LinkMethod("plex", "Plex"), LinkMethod("apikey", "API key")),
        fields = listOf(
            LinkField("url", "Server URL", FieldKind.URL),
            LinkField("apiKey", "API key", FieldKind.PASSWORD, methods = setOf("apikey"))
        )
    )

    @Test
    fun formCarriesTheCodeAndEscapesText() {
        val html = LinkPage.form(spec, "AB12CD")
        assertTrue(html.contains("name=\"c\" value=\"AB12CD\""))
        assertTrue(html.contains("Your server &lt;here&gt;"))
        assertFalse(html.contains("<here>"))
        assertTrue(html.contains("data-methods=\"apikey\""))
        assertTrue(html.contains("value=\"plex\" checked"))
    }

    @Test
    fun errorsRefillTheFormButNeverASecret() {
        val html = LinkPage.form(
            spec, "AB12CD", error = "Wrong key <b>",
            values = mapOf("method" to "apikey", "url" to "https://x.example.com\"><script>", "apiKey" to "s3cret")
        )
        assertTrue(html.contains("Wrong key &lt;b&gt;"))
        assertTrue(html.contains("value=\"apikey\" checked"))
        assertTrue(html.contains("https://x.example.com&quot;&gt;&lt;script&gt;"))
        assertFalse(html.contains("s3cret"))
    }

    @Test
    fun donePageNamesTheLink() {
        assertTrue(LinkPage.done(spec, "Alex @ host").contains("Linked as Alex @ host."))
    }
}
