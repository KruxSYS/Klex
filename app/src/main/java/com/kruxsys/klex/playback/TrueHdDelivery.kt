package com.kruxsys.klex.playback

import java.util.Locale

/**
 * How Plex delivers a stream it makes for us, when the chosen audio is TrueHD that may go out untouched.
 *
 * ✅ Plex's HLS is MPEG-TS, and Plex will copy TrueHD into it (stream type 0x83), but Media3's TS reader
 * (`DefaultTsPayloadReaderFactory`, still so in 1.11.2) has no TrueHD stream type: that HLS plays without sound. Plex's DASH puts
 * TrueHD in fragmented MP4 (`mlpa` + `dmlp`), which Media3 reads (checked against PMS 1.43.6: decision
 * `audio decision="copy"`, `container="mp4" protocol="dash"`). The Android profile has no DASH conversion
 * profile ("No conversion profile found for protocol dash", 4005), so one is added for this case only.
 * Everything else keeps the HLS request as it was.
 */
object TrueHdDelivery {

    const val HLS = "hls"
    const val DASH = "dash"

    /**
     * DASH when Plex makes the stream (no direct play) and the chosen audio is TrueHD this device may pass through
     * (passthrough on, and the TV/receiver takes TrueHD); else HLS, as before.
     * [videoPlaysInDash]: ✅ Plex's DASH keeps the Dolby Vision record (dvcC/dvvC in the init segment; its HLS drops
     * it), so a P5 or P7 video this device can't decode as Dolby Vision must stay on HLS ([DirectPlay.videoPlaysInDash]).
     */
    fun protocol(
        audioCodec: String?, passthroughOn: Boolean, canPassTrueHd: Boolean, directPlay: Boolean,
        videoPlaysInDash: Boolean = true, dashFailed: Boolean = false
    ): String =
        if (!directPlay && !dashFailed && passthroughOn && canPassTrueHd && videoPlaysInDash &&
            audioCodec?.lowercase(Locale.ROOT) == "truehd"
        ) DASH else HLS

    /**
     * ✅ A failed DASH stream retries once as the 2.6.0 HLS stream (Plex converts the TrueHD there), as a failed
     * direct play falls back to the transcoder; a failed HLS stream, or a second DASH failure, is a plain error.
     */
    fun retryWithHls(protocol: String, alreadyRetried: Boolean): Boolean = protocol == DASH && !alreadyRetried

    /** The DASH conversion profile for this case: video copied or converted to what the device decodes, TrueHD first. */
    fun dashTarget(hevc: Boolean): String =
        "add-transcode-target(type=videoProfile&context=streaming&protocol=dash&container=mp4" +
            "&videoCodec=${if (hevc) "hevc,h264" else "h264"}&audioCodec=truehd,eac3,ac3,aac)"

    /** The one PlexPlayback line for the TrueHD choice. */
    fun logLine(ratingKey: String, protocol: String, audioDecision: String?): String =
        "TrueHD $ratingKey: $protocol, Plex audio ${audioDecision ?: "?"}" +
            if (protocol == DASH && audioDecision == "copy") " (TrueHD passes through)" else ""
}
