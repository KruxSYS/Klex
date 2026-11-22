package com.example.plexsync.playback

/**
 * What to do with Plex's transcode decision before handing the stream to the player.
 *
 * ✅ Plex answers the decision with HTTP 200 even when it can't make a stream: the codes on the
 * `<MediaContainer>` say so (1xxx = fine, 2xxx and up = no). Starting anyway gets a 400 from
 * start.m3u8 and a black screen; e.g. a Dolby Vision 5 file with HDR off:
 * `generalDecisionCode="2000"` "Neither direct play nor conversion is available",
 * `transcodeDecisionCode="2003"` "File is unplayable. DoVi (Profile 5) color space is not supported."
 */
object DecisionCheck {

    sealed interface Outcome {
        /** Plex can make the stream (or didn't say it can't): start it. */
        data object Transcode : Outcome

        /** Plex can't convert, but the device plays the file itself once HDR off is set aside. */
        data object DirectPlayInstead : Outcome

        /** Nothing will play: tell the viewer [reason]. */
        data class Fail(val reason: String) : Outcome
    }

    /** True when Plex said it can't convert. A failed or code-less reply is not taken as a no. */
    fun cannotConvert(httpCode: Int, generalCode: Int?, transcodeCode: Int?): Boolean {
        if (httpCode !in 200..299) return false
        return (generalCode != null && generalCode >= 2000) || (transcodeCode != null && transcodeCode >= 2000)
    }

    /**
     * [directIfHdrAllowed]: direct play was blocked by HDR off **only** (the device can decode the
     * file and its chosen tracks, and direct play hasn't already failed for this item).
     */
    fun outcome(
        httpCode: Int,
        generalCode: Int?,
        transcodeCode: Int?,
        reasonText: String?,
        directIfHdrAllowed: Boolean
    ): Outcome {
        if (!cannotConvert(httpCode, generalCode, transcodeCode)) return Outcome.Transcode
        if (directIfHdrAllowed) return Outcome.DirectPlayInstead
        return Outcome.Fail(reason(reasonText))
    }

    /** Plex's own words, without its "File is unplayable." lead-in; a plain line when it gave none. */
    fun reason(text: String?): String {
        val t = text?.trim().orEmpty()
            .removePrefix("File is unplayable.").trim()
            .removeSuffix(".")
        return if (t.isEmpty()) "Plex can't convert this title for this device" else "Plex can't play this: $t"
    }
}
