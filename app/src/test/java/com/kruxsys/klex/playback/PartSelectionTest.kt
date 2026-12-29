package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexPlayback
import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.playback.PartSelection.Saved
import com.kruxsys.klex.playback.PartSelection.Update
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When a converted stream needs Plex's saved track selection changed, and to what. */
class PartSelectionTest {

    private fun stream(id: String, type: Int, selected: Boolean = false, default: Boolean = false) = PlexStream(
        id = id, streamType = type, language = null, languageCode = null, title = null, codec = null,
        selected = selected, isDefault = default, forced = false, channels = null, key = null
    )

    private fun file(audio: String? = "12", subtitle: String? = null) = listOf(
        stream("12", PlexStream.AUDIO, selected = audio == "12", default = true),
        stream("13", PlexStream.AUDIO, selected = audio == "13"),
        stream("14", PlexStream.SUBTITLE, selected = subtitle == "14", default = true),
        stream("15", PlexStream.SUBTITLE, selected = subtitle == "15")
    )

    private fun update(file: List<PlexStream>, audio: String?, burn: String? = null, converting: Boolean = true) =
        PartSelection.update(converting, PartSelection.saved(file), audio, burn)

    @Test fun theSameSelectionSendsNothing() {
        assertNull(update(file(), audio = "12"))
        assertNull(update(file(audio = "13", subtitle = "14"), audio = "13", burn = "14"))
    }

    @Test fun subtitlesOffTurnsASavedSubtitleOff() {
        // Off is Klex's default too: the settings and the player's list both say so.
        assertEquals(Update(null, "0"), update(file(subtitle = "14"), audio = "12"))
    }

    @Test fun subtitlesOffWithNoneSavedSendsNothing() {
        // A default (even forced) track in the file isn't a saved one: Plex doesn't burn it in.
        assertEquals("0", PartSelection.saved(file()).subtitleStreamId)
        assertNull(update(file(), audio = "12"))
    }

    @Test fun subtitlesOnByDefaultAsksForTheOneToBurn() {
        assertEquals(Update(null, "14"), update(file(), audio = "12", burn = "14"))
        assertEquals(Update(null, "15"), update(file(subtitle = "14"), audio = "12", burn = "15"))
    }

    @Test fun anExplicitPickOfBothTracksIsOneRequest() {
        assertEquals(Update("13", "15"), update(file(subtitle = "14"), audio = "13", burn = "15"))
        assertEquals(Update("13", null), update(file(), audio = "13"))
    }

    @Test fun aSubtitleKlexDrawsIsOffForPlex() {
        // A sidecar has no burn id: Plex's copy goes off, or it would show twice.
        assertEquals(Update(null, "0"), update(file(subtitle = "14"), audio = "12", burn = null))
    }

    @Test fun directPlaySendsNothing() {
        assertNull(update(file(subtitle = "14"), audio = "13", burn = "15", converting = false))
    }

    @Test fun audioWithNothingSetInKlexSendsNothing() {
        // Klex then plays the saved track, or with none saved the one Plex takes by itself.
        assertNull(update(file(audio = "13"), audio = "13"))
        assertNull(update(file(audio = null), audio = "12"))
        assertNull(update(file(audio = "13"), audio = null))
    }

    @Test fun whatWasSentIsNotSentAgain() {
        val saved = PartSelection.saved(file(subtitle = "14"))
        val sent = PartSelection.update(true, saved, "13", null)!!
        assertEquals(Saved("13", "0"), PartSelection.after(saved, sent))
        assertNull(PartSelection.update(true, PartSelection.after(saved, sent), "13", null))
        assertEquals(Saved("12", "0"), PartSelection.after(saved, Update(null, "0")))
    }

    @Test fun theDecisionSaysWhichSubtitleIsBurnedIn() {
        // PMS 1.43.6, asked with subtitles=none while subtitle 14 was saved on the file.
        val burned = """<Part><Stream id="12" selected="1" streamType="2" decision="transcode"/><Stream burn="1" codec="srt" default="1" id="14" selected="1" streamType="3" decision="burn" location="segments-av" /></Part>"""
        assertEquals("14", PlexPlayback.burnedSubtitleId(burned))
        assertNull(PlexPlayback.burnedSubtitleId(burned.replace("""decision="burn"""", """decision="ignore"""")))
        assertNull(PlexPlayback.burnedSubtitleId(""))
    }
}
