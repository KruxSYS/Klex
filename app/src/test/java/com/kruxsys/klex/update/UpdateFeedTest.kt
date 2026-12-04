package com.kruxsys.klex.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateFeedTest {

    private val feedUrl = "https://klex.example.com/downloads/latest.json"

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("update/$name")?.bufferedReader()?.readText() ?: error("missing fixture $name")

    private fun parse(name: String, allowCleartext: Boolean = false) = UpdateFeed.parse(fixture(name), feedUrl, allowCleartext)

    @Test
    fun parsesTheFeedAndIgnoresUnknownFields() {
        val info = parse("valid.json")
        assertEquals("2.6.1", info.version)
        assertEquals(14L, info.versionCode)
        assertEquals("https://klex.example.com/downloads/klex-2.6.1.apk", info.url)
        assertEquals(21601929L, info.sizeBytes)
        assertEquals("13d3f86214133ec061031f6f1417c09aa1115b009ea6e8282231a17208e17f62", info.sha256)
        assertEquals(28, info.minSdk)
        assertEquals("Updates from inside the app.\nSettings › Updates.", info.notes)
    }

    @Test
    fun theFeedPublishedToday_withoutNotes_parses() {
        val info = parse("published-2.5.0.json")
        assertEquals(12L, info.versionCode)
        assertNull(info.notes)
        assertEquals("https://klex.example.com/downloads/klex-2.5.0.apk", info.url)
    }

    @Test
    fun newerEqualOlder() {
        val info = parse("valid.json")
        assertEquals(UpdateAvailability.AVAILABLE, UpdateFeed.availability(info, installedCode = 13, sdkInt = 30))
        assertEquals(UpdateAvailability.UP_TO_DATE, UpdateFeed.availability(info, installedCode = 14, sdkInt = 30))
        assertEquals(UpdateAvailability.UP_TO_DATE, UpdateFeed.availability(info, installedCode = 15, sdkInt = 30))
    }

    @Test
    fun minSdkTooHigh() {
        val info = parse("min-sdk-high.json")
        assertEquals(UpdateAvailability.NEEDS_NEWER_ANDROID, UpdateFeed.availability(info, 13, 30))
        assertEquals(UpdateAvailability.AVAILABLE, UpdateFeed.availability(info, 13, 99))
    }

    @Test
    fun missingFieldsAreNeverOffered() {
        assertNull(parse("missing-url.json").url)
        assertEquals(UpdateAvailability.INCOMPLETE, UpdateFeed.availability(parse("missing-url.json"), 13, 30))
        assertEquals(UpdateAvailability.INCOMPLETE, UpdateFeed.availability(parse("missing-sha.json"), 13, 30))
        assertNull(parse("bad-sha.json").sha256)
        assertEquals(UpdateAvailability.INCOMPLETE, UpdateFeed.availability(parse("bad-sha.json"), 13, 30))
        assertNull(parse("missing-code.json").versionCode)
        assertEquals(UpdateAvailability.INCOMPLETE, UpdateFeed.availability(parse("missing-code.json"), 13, 30))
    }

    @Test
    fun anIncompleteFeedForAnOlderBuildIsStillUpToDate() {
        assertEquals(UpdateAvailability.UP_TO_DATE, UpdateFeed.availability(parse("missing-url.json"), 14, 30))
    }

    @Test
    fun absoluteUrlAndStringVersionCode() {
        val info = parse("absolute-url.json")
        assertEquals("https://mirror.example.com/files/klex-2.6.1.apk", info.url)
        assertEquals(14L, info.versionCode)
    }

    @Test
    fun plainHttpApkOnlyWithAnOverriddenFeed() {
        assertNull(parse("http-url.json").url)
        assertEquals(UpdateAvailability.INCOMPLETE, UpdateFeed.availability(parse("http-url.json"), 13, 30))
        assertEquals("http://mirror.example.com/klex-2.6.1.apk", parse("http-url.json", allowCleartext = true).url)
    }

    @Test(expected = UpdateFeedException::class)
    fun notJson() {
        UpdateFeed.parse("<html>502 Bad Gateway</html>", feedUrl, false)
    }

    @Test(expected = UpdateFeedException::class)
    fun aJsonArrayIsNotAFeed() {
        UpdateFeed.parse("[1,2]", feedUrl, false)
    }

    @Test
    fun notesAreCappedWithoutSplittingAnEmoji() {
        val long = "a".repeat(499) + "😀" + "tail"
        val capped = UpdateFeed.capNotes(long)
        assertEquals("a".repeat(499), capped)
        assertEquals(500, UpdateFeed.capNotes("b".repeat(800)).length)
        assertEquals("short", UpdateFeed.capNotes("short"))
    }

    @Test
    fun blankNotesAreNone() {
        val info = UpdateFeed.parse(
            """{"versionCode":14,"url":"/a.apk","sha256":"${"0".repeat(64)}","minSdk":28,"notes":"   "}""",
            feedUrl, false
        )
        assertNull(info.notes)
        assertEquals("14", info.version)
    }
}
