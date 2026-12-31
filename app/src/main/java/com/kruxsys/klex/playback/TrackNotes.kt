package com.kruxsys.klex.playback

import androidx.media3.common.util.UnstableApi
import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.ui.details.DetailsFormat
import java.util.Locale

/** The second line of an audio or subtitle track in the player's lists: only what its name doesn't say. Pure. */
object TrackNotes {

    /** "DD+ Atmos 5.1" under "Commentary"; nothing under "English (AAC 5.1)", which says it already. */
    fun audio(s: PlexStream): String? {
        val note = DetailsFormat.audioBadge(s.codec, s.channels, s.atmos) ?: return null
        val codec = DetailsFormat.audioBadge(s.codec, null)
        val said = listOfNotNull(s.codec, codec).any { s.label.contains(it, ignoreCase = true) }
        return note.takeUnless { said }
    }

    /** "SRT · forced lines only · restarts the stream". */
    fun subtitle(s: PlexStream, instantly: Boolean): String = listOfNotNull(
        s.codec?.let(::format)?.takeUnless { s.label.contains(it, ignoreCase = true) },
        "forced lines only".takeIf { s.forced && !s.label.contains("forced", ignoreCase = true) },
        if (instantly) "shows at once" else "restarts the stream"
    ).joinToString(" · ").replaceFirstChar { it.titlecase(Locale.ROOT) }

    /**
     * Whether a subtitle can come up without loading the stream again: only a track inside the [original] file, and
     * not while a subtitle file is attached beside it. ✅ A converted stream is always loaded again, for a text
     * subtitle too, so it never promises "at once" (it did up to 2.8.0).
     */
    @UnstableApi
    fun switchesInstantly(original: Boolean, fileAttached: Boolean, s: PlexStream): Boolean =
        original && !fileAttached && DirectPlay.isEmbeddedSubtitle(s)

    private fun format(codec: String): String = when (codec.lowercase(Locale.ROOT)) {
        "subrip" -> "SRT"
        "webvtt" -> "VTT"
        "hdmv_pgs_subtitle" -> "PGS"
        "dvd_subtitle" -> "VOBSUB"
        "mov_text", "tx3g" -> "Text"
        else -> codec.uppercase(Locale.ROOT)
    }
}
