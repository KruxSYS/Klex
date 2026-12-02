package com.kruxsys.klex.playback

import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioCapabilities
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexStream
import com.kruxsys.klex.jellyfin.JellyfinCaps
import java.util.Locale

/**
 * Whether this device can play a Plex file as it is, straight from the server with no transcoder.
 * ExoPlayer reads the containers itself; the codecs are checked against the device's decoders, and
 * Dolby/DTS audio may also go out untouched to the TV or receiver (passthrough).
 */
@UnstableApi
object DirectPlay {

    private val CONTAINERS = setOf("mkv", "matroska", "webm", "mp4", "m4v", "mov", "mpegts", "ts", "avi")

    private val VIDEO_MIME = mapOf(
        "h264" to MimeTypes.VIDEO_H264,
        "avc" to MimeTypes.VIDEO_H264,
        "hevc" to MimeTypes.VIDEO_H265,
        "h265" to MimeTypes.VIDEO_H265,
        "vp9" to MimeTypes.VIDEO_VP9,
        "vp8" to MimeTypes.VIDEO_VP8,
        "av1" to MimeTypes.VIDEO_AV1,
        "mpeg2video" to MimeTypes.VIDEO_MPEG2,
        "mpeg4" to MimeTypes.VIDEO_MP4V
    )

    /** An audio codec: its decoder mime type, and the encoding used when it can only be passed through. */
    private class AudioCodec(val mime: String, val passthrough: Int = C.ENCODING_INVALID)

    private val AUDIO = mapOf(
        "aac" to AudioCodec(MimeTypes.AUDIO_AAC),
        "mp3" to AudioCodec(MimeTypes.AUDIO_MPEG),
        "mp2" to AudioCodec(MimeTypes.AUDIO_MPEG_L2),
        "flac" to AudioCodec(MimeTypes.AUDIO_FLAC),
        "opus" to AudioCodec(MimeTypes.AUDIO_OPUS),
        "vorbis" to AudioCodec(MimeTypes.AUDIO_VORBIS),
        "alac" to AudioCodec(MimeTypes.AUDIO_ALAC),
        "ac3" to AudioCodec(MimeTypes.AUDIO_AC3, C.ENCODING_AC3),
        "eac3" to AudioCodec(MimeTypes.AUDIO_E_AC3, C.ENCODING_E_AC3),
        "dca" to AudioCodec(MimeTypes.AUDIO_DTS, C.ENCODING_DTS),
        "dts" to AudioCodec(MimeTypes.AUDIO_DTS, C.ENCODING_DTS),
        "truehd" to AudioCodec(MimeTypes.AUDIO_TRUEHD, C.ENCODING_DOLBY_TRUEHD)
    )

    /** Subtitle formats ExoPlayer renders from inside the file. */
    private val EMBEDDED_SUBTITLES = setOf(
        "srt", "subrip", "ass", "ssa", "webvtt", "vtt", "mov_text", "tx3g",
        "pgs", "hdmv_pgs_subtitle", "vobsub", "dvd_subtitle", "dvb_subtitle"
    )

    private val decoders: List<MediaCodecInfo> by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }
    }

    /**
     * Null when [meta] can be direct played with the [audio] and [subtitle] tracks chosen, otherwise
     * a short reason it can't (logged, and shown next to the quality).
     */
    fun blocker(
        context: Context,
        meta: PlexPlaybackMeta,
        audio: PlexStream?,
        subtitle: PlexStream?,
        passthrough: Boolean,
        hdr: Boolean = true
    ): String? {
        if (meta.partKey.isNullOrBlank()) return "no file"
        // The device can't turn HDR into SDR itself (Android 11 decoders have no tone-mapping request).
        if (!hdr && meta.isHdr) return "HDR off"
        val container = meta.mediaContainer?.lowercase(Locale.US)
        if (container !in CONTAINERS) return "${container ?: "unknown"} container"

        val video = meta.videoCodec?.lowercase(Locale.US)
        if (video != null) {
            val mime = VIDEO_MIME[video] ?: return "$video video"
            if (!hasVideoDecoder(mime, meta.sourceWidth, meta.sourceHeight)) {
                return "$video ${Qualities.resolutionLabel(Qualities.sourceTier(meta.sourceWidth, meta.sourceHeight)) ?: ""}".trim()
            }
            // Profile 5 has no HDR10 base layer: without a Dolby Vision decoder it shows green and purple.
            if (meta.doviProfile == 5 && hasDecoder(MimeTypes.VIDEO_DOLBY_VISION).not()) return "Dolby Vision 5"
        }

        val audioCodec = (audio?.codec ?: meta.audioCodec)?.lowercase(Locale.US)
        if (audioCodec != null && !canPlayAudio(context, audioCodec, passthrough)) {
            // Mention passthrough only for codecs it could carry (null != INVALID used to add it for unknown codecs).
            val passthroughWouldHelp = AUDIO[audioCodec]?.let { it.passthrough != C.ENCODING_INVALID } == true
            return "$audioCodec audio" + if (!passthrough && passthroughWouldHelp) ", passthrough off" else ""
        }

        if (subtitle != null && !canShowSubtitle(subtitle)) return "${subtitle.codec ?: "unknown"} subtitles"
        return null
    }

    /** Whether picking [stream] while direct playing needs no reload: it's a track inside the file. */
    fun isEmbeddedSubtitle(stream: PlexStream): Boolean =
        stream.streamIndex != null && stream.codec in EMBEDDED_SUBTITLES

    /**
     * Extra codecs Plex may put in its HLS stream when it can't direct play, so a 4K HEVC file whose
     * audio needs converting keeps its video untouched instead of being re-encoded.
     */
    fun transcodeProfileExtra(context: Context, meta: PlexPlaybackMeta, passthrough: Boolean, hdr: Boolean = true): String? {
        val parts = mutableListOf<String>()
        if (hasVideoDecoder(MimeTypes.VIDEO_H265, meta.sourceWidth, meta.sourceHeight)) {
            parts += "append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&videoCodec=hevc)"
        }
        val audio = listOf("ac3", "eac3").filter { canPlayAudio(context, it, passthrough) }
        if (audio.isNotEmpty()) {
            parts += "append-transcode-target-codec(type=videoProfile&context=streaming&protocol=hls&audioCodec=${audio.joinToString(",")})"
        }
        // ✅ Plex's Android profile limits converted AAC to 2 channels, and Plex's own 5.1 -> stereo fold-down is
        // scaled to avoid clipping, so every transcoded surround film played far quieter than direct play.
        // Asking for up to 5.1 AAC leaves the fold-down to this device (Android's downmix, or ours), at the
        // same level as direct play. A stereo source stays stereo.
        parts += "add-limitation(scope=audioCodec&scopeName=aac&type=upperBound&name=audio.channels&value=6&replace=true)"
        // ✅ Plex's Android profile caps every transcode at 1080p / ~20 Mbps, ignoring videoResolution and
        // maxVideoBitrate, so 4K HDR video that could be copied was re-encoded down. Only replacing the
        // profile's limitations lifts it; done when this device decodes 4K in whichever codec Plex outputs.
        val decodes4k = hasVideoDecoder(MimeTypes.VIDEO_H264, 3840, 2160) && hasVideoDecoder(MimeTypes.VIDEO_H265, 3840, 2160)
        android.util.Log.i("PlexPlayback", "Transcode profile: 4K decode=$decodes4k passthrough=$passthrough")
        if (decodes4k) {
            parts += "add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.width&value=3840&replace=true)"
            parts += "add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.height&value=2160&replace=true)"
            parts += "add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitrate&value=200000&replace=true)"
        }
        // HDR off: HDR needs 10-bit video, so allowing only 8-bit makes Plex convert the picture to SDR (tone
        // mapped when the server has that on) instead of copying it.
        if (!hdr && meta.isHdr) {
            parts += "add-limitation(scope=videoCodec&scopeName=*&type=upperBound&name=video.bitDepth&value=8&replace=true)"
        }
        return parts.joinToString("+").ifBlank { null }
    }

    /**
     * The same checks as [blocker], as Jellyfin's DeviceProfile wants them: the video codecs this device
     * decodes at [meta]'s size, the audio codecs it decodes (or may pass through), and the quality limits.
     */
    fun jellyfinCaps(context: Context, meta: PlexPlaybackMeta, passthrough: Boolean, maxBitrate: Long?, maxHeight: Int?, hdr: Boolean): JellyfinCaps {
        val video = listOf("h264", "hevc", "vp9", "av1", "mpeg2video")
            .filter { codec -> VIDEO_MIME[codec]?.let { hasVideoDecoder(it, meta.sourceWidth, meta.sourceHeight) } == true }
        val audio = listOf("aac", "mp3", "ac3", "eac3", "opus", "flac", "vorbis", "dts", "truehd")
            .filter { canPlayAudio(context, it, passthrough) }
        return JellyfinCaps(videoCodecs = video, audioCodecs = audio, maxBitrate = maxBitrate, maxHeight = maxHeight, hdr = hdr)
    }

    private fun canShowSubtitle(stream: PlexStream): Boolean =
        if (stream.streamIndex != null) stream.codec in EMBEDDED_SUBTITLES
        else PlaybackController.sidecarMimeType(stream) != null

    private fun canPlayAudio(context: Context, codec: String, passthrough: Boolean): Boolean {
        if (codec.startsWith("pcm")) return true
        val known = AUDIO[codec] ?: return false
        if (hasDecoder(known.mime)) return true
        return passthrough && known.passthrough != C.ENCODING_INVALID &&
                AudioCapabilities.getCapabilities(context, AudioAttributes.DEFAULT, null).supportsEncoding(known.passthrough)
    }

    private fun hasDecoder(mime: String): Boolean = decodersFor(mime).isNotEmpty()

    private fun hasVideoDecoder(mime: String, width: Int?, height: Int?): Boolean = decodersFor(mime).any { info ->
        if (width == null || height == null || width <= 0 || height <= 0) return@any true
        val caps = runCatching { info.getCapabilitiesForType(mime).videoCapabilities }.getOrNull() ?: return@any true
        caps.isSizeSupported(width, height) || caps.isSizeSupported(height, width)
    }

    private fun decodersFor(mime: String): List<MediaCodecInfo> =
        decoders.filter { info -> info.supportedTypes.any { it.equals(mime, ignoreCase = true) } }
}
