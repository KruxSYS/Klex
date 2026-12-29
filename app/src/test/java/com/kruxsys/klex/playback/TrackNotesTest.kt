package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TrackNotesTest {
    private fun stream(title: String?, codec: String?, channels: Int? = null, forced: Boolean = false, atmos: Boolean = false) = PlexStream(
        id = "1", streamType = PlexStream.AUDIO, language = "English", languageCode = "eng", title = title, codec = codec,
        selected = false, isDefault = false, forced = forced, channels = channels, key = null, atmos = atmos
    )

    @Test
    fun anAudioNameThatSaysItAllHasNoNote() {
        assertNull(TrackNotes.audio(stream("English (AAC 5.1)", "aac", 6)))
        assertNull(TrackNotes.audio(stream("English (Dolby Digital 5.1)", "ac3", 6)))
        assertNull(TrackNotes.audio(stream("English", null)))
    }

    @Test
    fun anAudioNameWithoutTheFormatGetsIt() {
        assertEquals("AAC Stereo", TrackNotes.audio(stream("Commentary", "aac", 2)))
        assertEquals("TrueHD Atmos 7.1", TrackNotes.audio(stream(null, "truehd", 8, atmos = true)))
    }

    @Test
    fun aSubtitleSaysWhatPickingItDoes() {
        assertEquals("Shows at once", TrackNotes.subtitle(stream("English (SRT)", "srt"), instantly = true))
        assertEquals("PGS · restarts the stream", TrackNotes.subtitle(stream("English", "hdmv_pgs_subtitle"), instantly = false))
        assertEquals("SRT · forced lines only · shows at once", TrackNotes.subtitle(stream("English", "subrip", forced = true), instantly = true))
        assertEquals("Shows at once", TrackNotes.subtitle(stream("English (SRT forced)", "srt", forced = true), instantly = true))
    }
}
