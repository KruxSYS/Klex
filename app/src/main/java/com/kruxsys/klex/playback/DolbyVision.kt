package com.kruxsys.klex.playback

import java.util.Locale

/**
 * Dolby Vision Profile 7 (UHD Blu-ray: an HDR10 base layer plus an enhancement layer and RPU), decided once
 * from the device's facts and used both by [DirectPlay.blocker] (Plex, Jellyfin and downloads all share it)
 * and by the player's video renderer, so the two can never disagree.
 *
 * Media3 (still so in 1.11.2) falls back to the plain HEVC decoder for profiles 4 and 8 (`MediaCodecUtil
 * .getAlternativeCodecMimeType`), but not for 7: without a DV decoder that takes it, a P7 file had no decoder
 * at all. The base layer is ordinary HEVC Main 10 HDR10 (the enhancement layer and RPU travel in NAL unit
 * types an HEVC decoder skips), so it can be shown as HDR10 — the same thing Plex's own conversion keeps.
 */
object DolbyVision {

    /** `MediaCodecInfo.CodecProfileLevel.DolbyVisionProfileDvheDtb`: profile 7. */
    const val PROFILE_DVHE_DTB = 0x80

    /**
     * ✅ Path (b), the HDR10 base layer on the HEVC decoder, is built (the renderer hook in PlaybackController) but
     * OFF: it could not be verified on a device (2026-12-10: the pipeline's TV emulator has no HEVC Main 10 decoder
     * at all, and the SHIELD is install-only). Shipped is path (c): without a DV decoder that lists profile 7 on a DV
     * screen, a P7 file doesn't direct play ("Dolby Vision 7") and Plex/Jellyfin remux it — both copy the video
     * and drop the DV signalling, so the HEVC decoder shows the same HDR10 base layer from the server's stream.
     * Turn on only after a real P7 file played right through the hook on a device without a P7 DV decoder.
     */
    const val BASE_LAYER_ENABLED = false

    enum class Path { DOLBY_VISION, BASE_LAYER, BLOCKED }

    /**
     * What the device offers for a P7 file of a given size: the `MediaCodecInfo` profile constants its
     * `video/dolby-vision` decoders list, whether the screen reports Dolby Vision, and whether an HEVC decoder
     * takes Main 10 at the file's size.
     */
    data class Facts(
        val dvDecoderProfiles: Set<Int>,
        val displayDolbyVision: Boolean,
        val hevcMain10AtSize: Boolean
    ) {
        val dvDecoderTakesP7: Boolean get() = PROFILE_DVHE_DTB in dvDecoderProfiles
    }

    /**
     * How a P7 file plays: as Dolby Vision when a DV decoder lists profile 7 and the screen shows DV (Media3's
     * own rule for P8: no DV screen means the base layer); else on the base layer when HEVC Main 10 takes it
     * and HDR may reach the screen; else not directly at all.
     */
    fun p7Path(facts: Facts, hdrAllowed: Boolean, baseLayerEnabled: Boolean = BASE_LAYER_ENABLED): Path = when {
        !hdrAllowed -> Path.BLOCKED
        facts.dvDecoderTakesP7 && facts.displayDolbyVision -> Path.DOLBY_VISION
        baseLayerEnabled && facts.hevcMain10AtSize -> Path.BASE_LAYER
        else -> Path.BLOCKED
    }

    /** [DirectPlay.blocker]'s reason for a P7 file, or null when it may direct play. */
    fun p7Blocker(doviProfile: Int?, facts: Facts, hdrAllowed: Boolean, baseLayerEnabled: Boolean = BASE_LAYER_ENABLED): String? =
        if (doviProfile == 7 && p7Path(facts, hdrAllowed, baseLayerEnabled) == Path.BLOCKED) "Dolby Vision 7" else null

    /** The profile in a DV codecs string ("dvhe.07.06", "dvh1.08.06", "dav1.10.01"), or null. */
    fun profileOf(codecs: String?): Int? {
        val entry = codecs?.split(',')?.map { it.trim().lowercase(Locale.ROOT) }
            ?.firstOrNull { it.startsWith("dvhe.") || it.startsWith("dvh1.") || it.startsWith("dvav.") || it.startsWith("dva1.") || it.startsWith("dav1.") }
            ?: return null
        return entry.split('.').getOrNull(1)?.toIntOrNull()
    }

    /** The one PlexPlayback line for a P7 decision. */
    fun logLine(compatId: Int?, facts: Facts, path: Path): String =
        "DV7 compat=${compatId ?: "?"} dvDecoderP7=${if (facts.dvDecoderTakesP7) "yes" else "no"} " +
            "display=${if (facts.displayDolbyVision) "yes" else "no"} hevcMain10=${if (facts.hevcMain10AtSize) "yes" else "no"} -> $path"
}
