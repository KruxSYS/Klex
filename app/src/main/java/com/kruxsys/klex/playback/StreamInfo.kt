package com.kruxsys.klex.playback

import com.kruxsys.klex.ui.details.DetailsFormat
import java.util.Locale

/**
 * What the player says about the stream (Settings › Show stream info, and the Quality row): first in plain words what
 * plays and why, then the technical detail. Pure.
 */
object StreamInfo {

    /** Why an original that was tried is converted after all. */
    const val FAILED = "the original failed on this device"
    const val NOT_SENT = "the server didn't send the original"

    /** How the title reaches the player. */
    enum class Delivery { DOWNLOADED, ORIGINAL, REPACKAGED, SOUND_CONVERTED, CONVERTED }

    /** What a Plex server decided ([video] / [audio]: "copy", "directplay" or "transcode"). */
    fun plexDelivery(video: String?, audio: String?): Delivery = when {
        video != "copy" && video != "directplay" -> Delivery.CONVERTED
        audio == "transcode" -> Delivery.SOUND_CONVERTED
        else -> Delivery.REPACKAGED
    }

    /** The same from Jellyfin's or Emby's reasons for a stream of its own ("ContainerNotSupported,AudioCodecNotSupported"). */
    fun mediaBrowserDelivery(reasons: String?): Delivery {
        val all = reasons?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return when {
            all.isEmpty() -> Delivery.CONVERTED
            all.all { it == "ContainerNotSupported" } -> Delivery.REPACKAGED
            all.all { it == "ContainerNotSupported" || it.startsWith("Audio") } -> Delivery.SOUND_CONVERTED
            else -> Delivery.CONVERTED
        }
    }

    /** "Playing the original file" / "Converted by Plex because this device can't play DTS sound". */
    fun how(delivery: Delivery, server: String, blocker: String?): String {
        val what = when (delivery) {
            Delivery.DOWNLOADED -> return "Playing the downloaded copy"
            Delivery.ORIGINAL -> return "Playing the original file"
            Delivery.REPACKAGED -> "Original picture and sound, repackaged by $server"
            Delivery.SOUND_CONVERTED -> "Original picture, sound converted by $server"
            Delivery.CONVERTED -> "Converted by $server"
        }
        return listOfNotNull(what, why(blocker)?.let { "because $it" }).joinToString(" ")
    }

    /** [DirectPlay.blocker]'s short reason as the end of a sentence, or null when it says nothing to a viewer. */
    fun why(blocker: String?): String? {
        val b = blocker?.trim().orEmpty()
        return when {
            b == FAILED || b == NOT_SENT -> b
            b == "HDR off" -> "HDR is off"
            b == "off in Settings" -> "playing originals is off in Settings"
            b.startsWith("Dolby Vision") -> "this device can't play this kind of Dolby Vision"
            b.endsWith(" container") -> "this device can't open ${b.removeSuffix(" container").uppercase(Locale.ROOT)} files"
                .takeUnless { b.startsWith("unknown") }
            b.endsWith(" subtitles") -> "its subtitles have to be drawn into the picture"
            b.contains(" audio") -> {
                val sound = "this device can't play ${sound(b.substringBefore(" audio"), null)} sound"
                if (b.endsWith("passthrough off")) "$sound and passthrough is off" else sound
            }
            b.endsWith(" video") -> "this device can't play ${codec(b.removeSuffix(" video"))} video"
            VIDEO.containsKey(b.substringBefore(' ')) ->
                "this device can't play ${listOf(b.substringAfter(' ', "").trim(), codec(b.substringBefore(' '))).filter { it.isNotEmpty() }.joinToString(" ")} video"
            else -> null
        }
    }

    /**
     * "4K HDR10", "1080p". [hdr] is what reaches the screen (null = SDR); SDR is only worth a word when the file is HDR.
     */
    fun picture(width: Int, height: Int, hdr: String?, fileIsHdr: Boolean): String? {
        if (width <= 0 || height <= 0) return null
        val size = Qualities.resolutionLabel(Qualities.sourceTier(width, height))
        return listOfNotNull(size, hdr ?: "SDR".takeIf { fileIsHdr }).joinToString(" ")
    }

    /** "Dolby Digital 5.1", "TrueHD Atmos 7.1", from what the player was given ([mime]). */
    fun sound(mime: String?, channels: Int?, atmos: Boolean = false): String? {
        val name = mime?.substringAfter('/')?.lowercase(Locale.ROOT)
        return DetailsFormat.audioBadge(SOUND_MIMES[name] ?: name, channels, atmos)
    }

    /** "3840×2160 · hvc1.2.4.L153 · 23.98 fps · 62.3 Mbps · true-hd 8 ch · 0 frames dropped". */
    fun technical(
        width: Int, height: Int, videoCodec: String?, frameRate: Float, bitrate: Int,
        audioMime: String?, audioChannels: Int, dropped: Int?, notes: List<String?> = emptyList()
    ): String = buildList {
        if (width > 0 && height > 0) add("$width×$height")
        videoCodec?.let { add(it.substringAfter('/')) }
        if (frameRate > 0f) add(String.format(Locale.ROOT, "%.2f", frameRate).trimEnd('0').trimEnd('.') + " fps")
        if (bitrate > 0) add(String.format(Locale.ROOT, "%.1f Mbps", bitrate / 1_000_000.0))
        audioMime?.let { add(listOfNotNull(it.substringAfter('/'), "$audioChannels ch".takeIf { audioChannels > 0 }).joinToString(" ")) }
        addAll(notes.filterNotNull().filter { it.isNotBlank() })
        dropped?.let { add(if (it == 1) "1 frame dropped" else "$it frames dropped") }
    }.joinToString(" · ")

    private fun codec(name: String): String = VIDEO[name] ?: name.uppercase(Locale.ROOT)

    private val VIDEO = mapOf(
        "hevc" to "HEVC", "h264" to "H.264", "av1" to "AV1", "vp9" to "VP9", "vp8" to "VP8",
        "mpeg2video" to "MPEG-2", "mpeg4" to "MPEG-4", "vc1" to "VC-1"
    )

    /** Media3's audio types that aren't already named like the servers' codecs. */
    private val SOUND_MIMES = mapOf(
        "eac3-joc" to "eac3", "true-hd" to "truehd", "vnd.dts" to "dts", "vnd.dts.hd" to "dts-hd", "vnd.dts.hd;profile=lbr" to "dts-hd",
        "mp4a-latm" to "aac", "mpeg" to "mp3", "raw" to "PCM"
    )
}
