package com.kruxsys.klex.playback

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class SubtitleShiftTest {

    private val defaultLocale = Locale.getDefault()

    @After
    fun restoreLocale() = Locale.setDefault(defaultLocale)

    private val srt = """
        1
        00:00:01,500 --> 00:00:04,000
        Hello 12:34:56,789 in text stays

        2
        01:59:59,900 --> 02:00:01,000
        Bye
    """.trimIndent()

    @Test
    fun srtCuesMoveLater() {
        val out = SubtitleShift.shiftText(srt, 250, vtt = false).lines()
        assertEquals("00:00:01,750 --> 00:00:04,250", out[1])
        assertEquals("Hello 12:34:56,789 in text stays", out[2])
        assertEquals("02:00:00,150 --> 02:00:01,250", out[5])
    }

    /** ✅ Files saved as "Unicode" on Windows: the shifted copy lost its cues. */
    @Test
    fun utf16FilesMoveToo() {
        val windows = srt.replace("\n", "\r\n").replace("Bye", "Žluťoučký kůň")
        val expected = SubtitleShift.shiftText(windows, 250, vtt = false)
        for (bytes in listOf(
            byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + windows.toByteArray(Charsets.UTF_16LE),
            byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + windows.toByteArray(Charsets.UTF_16BE)
        )) assertEquals(expected, String(SubtitleShift.shiftBytes(bytes, 250, vtt = false), Charsets.UTF_8))
    }

    @Test
    fun otherEncodingsAreKeptAsTheyAre() {
        for (charset in listOf(Charsets.UTF_8, Charsets.ISO_8859_1)) {
            val bytes = srt.replace("Bye", "Café").toByteArray(charset)
            assertEquals("Café", String(SubtitleShift.shiftBytes(bytes, 250, vtt = false), charset).lines()[6])
        }
    }

    @Test
    fun earlierShiftClampsAtZero() {
        val out = SubtitleShift.shiftText(srt, -2000, vtt = false).lines()
        assertEquals("00:00:00,000 --> 00:00:02,000", out[1])
    }

    @Test
    fun vttKeepsShortFormUnderAnHourAndCueSettings() {
        val vtt = "WEBVTT\n\n00:59.000 --> 01:02.500 align:start\nHi\n"
        val out = SubtitleShift.shiftText(vtt, 1500, vtt = true).lines()
        assertEquals("01:00.500 --> 01:04.000 align:start", out[2])
        // Crossing the hour, the short form grows its hours.
        val late = SubtitleShift.shiftText("59:59.000 --> 59:59.900", 2000, vtt = true)
        assertEquals("01:00:01.000 --> 01:00:01.900", late)
    }

    @Test
    fun hoursPastNinetyNine() {
        assertEquals("100:00:00,500 --> 100:00:01,000",
            SubtitleShift.shiftText("99:59:59,500 --> 100:00:00,000", 1000, vtt = false))
    }

    /** Regression: device-locale formatting wrote Arabic/Persian digits into the shifted file. */
    @Test
    fun asciiDigitsInAnyLocale() {
        Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
        assertEquals("00:00:02,000 --> 00:00:03,000",
            SubtitleShift.shiftText("00:00:01,000 --> 00:00:02,000", 1000, vtt = false))
        Locale.setDefault(Locale.forLanguageTag("fa-IR"))
        assertEquals("+0.25 s", SubtitleShift.label(250))
    }

    @Test
    fun labels() {
        assertEquals("Off", SubtitleShift.label(0))
        assertEquals("+1.5 s", SubtitleShift.label(1500))
        assertEquals("−0.50 s", SubtitleShift.label(-500))
    }

    /** Regression: in comma locales "20,0 Mbps" escaped the ".0" cleanup. */
    @Test
    fun bitrateLabelInCommaLocale() {
        Locale.setDefault(Locale.GERMANY)
        assertEquals("20 Mbps", Qualities.bitrateLabel(20000))
        assertEquals("1.5 Mbps", Qualities.bitrateLabel(1500))
    }
}
