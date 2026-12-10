package com.kruxsys.klex.playback

import java.util.Locale

/**
 * Dolby Atmos, as far as the server's text says. Atmos rides inside E-AC-3 (JOC) or TrueHD, and neither the
 * codec nor the channel count tells it apart, so only the server's labels count: Plex's stream `title`,
 * `displayTitle`, `extendedDisplayTitle` and `profile` ("dolby digital plus + dolby atmos"), Jellyfin's
 * `DisplayTitle`, `Title` and `Profile` ("Dolby TrueHD + Dolby Atmos"). No bitstream sniffing.
 */
object AudioLabels {

    fun isAtmos(vararg texts: String?): Boolean = texts.any { it?.contains("atmos", ignoreCase = true) == true }

    /** The output mime types that are still [sourceCodec] (Plex/Jellyfin codec names) as it is in the file. */
    private fun sameCodec(sourceCodec: String?, outputMime: String?): Boolean {
        val mime = outputMime?.lowercase(Locale.ROOT) ?: return false
        return when (sourceCodec?.lowercase(Locale.ROOT)) {
            "truehd" -> mime == "audio/true-hd"
            "eac3" -> mime == "audio/eac3" || mime == "audio/eac3-joc"
            else -> false
        }
    }

    /**
     * Whether the stream info line may say "Atmos": the source track is Atmos and what plays is that track as it
     * is — direct play, or a server stream that copied it (the player's audio is still TrueHD / E-AC-3).
     * A server that converted it (to AAC, AC-3, or TrueHD to E-AC-3) loses Atmos, so nothing is said.
     */
    fun streamInfoAtmos(sourceAtmos: Boolean, sourceCodec: String?, outputMime: String?, directPlay: Boolean): Boolean {
        if (!sourceAtmos || outputMime.isNullOrBlank()) return false
        if (directPlay) return true
        return sameCodec(sourceCodec, outputMime)
    }
}
