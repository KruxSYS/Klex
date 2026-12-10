package com.kruxsys.klex.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioLabelsTest {

    @Test
    fun atmosFromServerText() {
        assertTrue(AudioLabels.isAtmos(null, "English (TrueHD Atmos 7.1)"))
        assertTrue(AudioLabels.isAtmos("dolby digital plus + dolby atmos"))
        assertTrue(AudioLabels.isAtmos("Dolby TrueHD + Dolby Atmos"))
        assertTrue(AudioLabels.isAtmos("ATMOS"))
        assertFalse(AudioLabels.isAtmos("English (EAC3 7.1)", "DDP 7.1", null))
        assertFalse(AudioLabels.isAtmos())
    }

    @Test
    fun directPlayShowsAtmos() {
        assertTrue(AudioLabels.streamInfoAtmos(true, "truehd", "audio/true-hd", directPlay = true))
        assertTrue(AudioLabels.streamInfoAtmos(true, "eac3", "audio/eac3-joc", directPlay = true))
    }

    @Test
    fun copiedByServerShowsAtmos() {
        assertTrue(AudioLabels.streamInfoAtmos(true, "eac3", "audio/eac3", directPlay = false))
        assertTrue(AudioLabels.streamInfoAtmos(true, "eac3", "audio/eac3-joc", directPlay = false))
        assertTrue(AudioLabels.streamInfoAtmos(true, "truehd", "audio/true-hd", directPlay = false))
    }

    @Test
    fun convertedByServerHidesAtmos() {
        assertFalse(AudioLabels.streamInfoAtmos(true, "eac3", "audio/mp4a-latm", directPlay = false))
        assertFalse(AudioLabels.streamInfoAtmos(true, "truehd", "audio/ac3", directPlay = false))
        // TrueHD converted to E-AC-3 is no longer the Atmos track.
        assertFalse(AudioLabels.streamInfoAtmos(true, "truehd", "audio/eac3", directPlay = false))
    }

    @Test
    fun nonAtmosOrNoAudio() {
        assertFalse(AudioLabels.streamInfoAtmos(false, "eac3", "audio/eac3-joc", directPlay = true))
        assertFalse(AudioLabels.streamInfoAtmos(true, "eac3", null, directPlay = true))
    }
}
