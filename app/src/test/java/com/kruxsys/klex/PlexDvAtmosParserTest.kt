package com.kruxsys.klex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory

/** Plex's DOVI configuration record and Atmos labels (synthetic fixtures in app/src/test/resources/playback). */
class PlexDvAtmosParserTest {

    private fun text(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("playback/$name")?.bufferedReader()?.readText() ?: error("missing $name")

    private fun details(name: String): PlexDetails = text(name).byteInputStream().use {
        PlexDetailsParser.parseDetails(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement)!!
    }

    @Test
    fun profile7RecordIsParsed() {
        val m = PlexPlaybackParser.parseXml(text("p7_truehd_atmos.xml"), "9001")
        assertEquals(7, m.doviProfile)
        assertEquals(6, m.doviBlCompatId)
        assertEquals(true, m.doviElPresent)
        assertEquals(true, m.doviRpuPresent)
        assertEquals("Dolby Vision", m.hdrFormat)
    }

    @Test
    fun missingDoviAttributesStayNull() {
        val m = PlexPlaybackParser.parseXml(text("eac3_atmos.xml"), "9002")
        assertEquals(8, m.doviProfile)
        assertNull(m.doviBlCompatId)
        assertNull(m.doviElPresent)
        assertNull(m.doviRpuPresent)
    }

    @Test
    fun noDoviAtAll() {
        val xml = text("eac3_atmos.xml").replace(" DOVIProfile=\"8\"", "")
        val m = PlexPlaybackParser.parseXml(xml, "9002")
        assertNull(m.doviProfile)
        assertEquals("HDR10", m.hdrFormat)
    }

    @Test
    fun atmosTrueHdFromExtendedTitle() {
        val m = PlexPlaybackParser.parseXml(text("p7_truehd_atmos.xml"), "9001")
        val audio = m.streams.filter { it.streamType == PlexStream.AUDIO }
        assertTrue(audio.first { it.id == "9302" }.atmos)
        assertFalse(audio.first { it.id == "9303" }.atmos)
        assertFalse(m.streams.first { it.id == "9304" }.atmos) // subtitles never
    }

    @Test
    fun atmosEac3FromStreamProfile() {
        val m = PlexPlaybackParser.parseXml(text("eac3_atmos.xml"), "9002")
        assertTrue(m.streams.first { it.id == "9312" }.atmos)
        assertFalse(m.streams.first { it.id == "9313" }.atmos)
    }

    @Test
    fun detailsDefaultAudioAtmos() {
        val d = details("p7_truehd_atmos.xml")
        assertEquals("truehd", d.audioCodec)
        assertEquals(8, d.audioChannels)
        assertTrue(d.audioAtmos)
        assertEquals("Dolby Vision", d.hdrFormat)
        assertTrue(details("eac3_atmos.xml").audioAtmos)
    }

    @Test
    fun detailsWithoutAtmos() {
        val xml = text("eac3_atmos.xml").replace("profile=\"dolby digital plus + dolby atmos\" ", "")
        val d = xml.byteInputStream().use {
            PlexDetailsParser.parseDetails(DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it).documentElement)!!
        }
        // The Media's audioProfile alone doesn't count: only the stream's own text does.
        assertFalse(d.audioAtmos)
    }
}
