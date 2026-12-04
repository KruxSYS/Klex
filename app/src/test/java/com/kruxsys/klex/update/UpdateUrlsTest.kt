package com.kruxsys.klex.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateUrlsTest {

    private val feed = "https://klex.example.com/downloads/latest.json"

    @Test
    fun relativeAgainstTheFeed() {
        assertEquals("https://klex.example.com/downloads/klex-2.6.0.apk", UpdateUrls.resolve(feed, "/downloads/klex-2.6.0.apk", false))
        assertEquals("https://klex.example.com/downloads/klex-2.6.0.apk", UpdateUrls.resolve(feed, "klex-2.6.0.apk", false))
    }

    @Test
    fun absoluteIsKept() {
        assertEquals("https://cdn.example.com/k.apk", UpdateUrls.resolve(feed, "https://cdn.example.com/k.apk", false))
    }

    @Test
    fun cleartextOnlyWhenAllowed() {
        assertNull(UpdateUrls.resolve(feed, "http://cdn.example.com/k.apk", false))
        assertEquals("http://cdn.example.com/k.apk", UpdateUrls.resolve(feed, "http://cdn.example.com/k.apk", true))
        // A test feed on plain http resolves its relative APK to http too.
        assertEquals("http://10.0.0.5:8791/k.apk", UpdateUrls.resolve("http://10.0.0.5:8791/latest.json", "/k.apk", true))
        assertNull(UpdateUrls.resolve("http://10.0.0.5:8791/latest.json", "/k.apk", false))
    }

    @Test
    fun otherSchemesCredentialsAndGarbageAreRefused() {
        assertNull(UpdateUrls.resolve(feed, "file:///sdcard/k.apk", true))
        assertNull(UpdateUrls.resolve(feed, "content://x/k.apk", true))
        assertNull(UpdateUrls.resolve(feed, "https://user:pw@cdn.example.com/k.apk", true))
        assertNull(UpdateUrls.resolve(feed, "https://exa mple.com/k.apk", true))
        assertNull(UpdateUrls.resolve("not a url", "/k.apk", true))
    }

    @Test
    fun feedAddress() {
        assertTrue(UpdateUrls.feedAllowed(feed, false))
        assertFalse(UpdateUrls.feedAllowed("", true))
        assertFalse(UpdateUrls.feedAllowed("http://klex.example.com/latest.json", false))
        assertTrue(UpdateUrls.feedAllowed("http://klex.example.com/latest.json", true))
        assertFalse(UpdateUrls.feedAllowed("ftp://klex.example.com/latest.json", true))
    }
}
