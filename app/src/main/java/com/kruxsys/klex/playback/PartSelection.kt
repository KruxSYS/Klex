package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexStream

/**
 * The audio and subtitle Plex has saved as selected on a file, and when Klex has to change them.
 *
 * ✅ When Plex converts, it uses **only** this saved selection. `audioStreamID` in the stream URL is ignored,
 * and a saved subtitle is burned in whatever the URL says (`subtitles=none` and 15 other spellings, checked
 * against PMS 1.43.6). So the selection is saved before a converted stream starts, but only when it differs:
 * it belongs to the viewer's Plex account, and their other Plex apps see it too. Direct play never needs it.
 */
object PartSelection {
    /** Plex's id for "no subtitle". */
    const val OFF = "0"

    /** What the file has saved; [subtitleStreamId] is [OFF] when no subtitle is. */
    data class Saved(val audioStreamId: String?, val subtitleStreamId: String)

    /** What to save; null leaves that track as it is. */
    data class Update(val audioStreamId: String?, val subtitleStreamId: String?)

    /** From fresh file details. With no audio marked selected, Plex plays the default one, else the first. */
    fun saved(streams: List<PlexStream>): Saved {
        val audio = streams.filter { it.streamType == PlexStream.AUDIO }
        return Saved(
            (audio.firstOrNull { it.selected } ?: audio.firstOrNull { it.isDefault } ?: audio.firstOrNull())?.id,
            streams.firstOrNull { it.streamType == PlexStream.SUBTITLE && it.selected }?.id ?: OFF
        )
    }

    /**
     * Null when nothing has to be sent. [audioStreamId] is the track Klex will play (the saved one when nothing
     * is set in Klex); [burnStreamId] the subtitle Plex should draw, null for none: subtitles off (also by
     * default) and a subtitle Klex draws itself, which would otherwise show twice.
     */
    fun update(converting: Boolean, saved: Saved, audioStreamId: String?, burnStreamId: String?): Update? {
        if (!converting) return null
        val audio = audioStreamId?.takeIf { it != saved.audioStreamId }
        val subtitle = (burnStreamId ?: OFF).takeIf { it != saved.subtitleStreamId }
        return if (audio == null && subtitle == null) null else Update(audio, subtitle)
    }

    /** What the file has saved once [update] was accepted. */
    fun after(saved: Saved, update: Update) =
        Saved(update.audioStreamId ?: saved.audioStreamId, update.subtitleStreamId ?: saved.subtitleStreamId)
}
