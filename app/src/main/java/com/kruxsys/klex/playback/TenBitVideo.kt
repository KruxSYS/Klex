package com.kruxsys.klex.playback

/**
 * 10-bit video needs a decoder that says it takes it. Many older phones and TV boxes list HEVC (or H.264) for 8 bits
 * only. ✅ Klex went by the codec and size alone: HDR10 started, failed, and Plex was then allowed to copy the very same
 * video into its stream, so on such a device it never played. Pure.
 */
object TenBitVideo {
    // MediaCodecInfo.CodecProfileLevel, by codec: the profiles that decode 10 bits.
    private val PROFILES = mapOf(
        "hevc" to setOf(0x2, 0x1000, 0x2000),              // Main10, Main10HDR10, Main10HDR10Plus
        "h264" to setOf(0x10, 0x20, 0x40),                 // High10, High422, High444
        "vp9" to setOf(0x4, 0x8, 0x1000, 0x2000, 0x4000, 0x8000), // Profile2, Profile3 and their HDR variants
        "av1" to setOf(0x2, 0x1000, 0x2000)                // Main10, Main10HDR10, Main10HDR10Plus
    )
    private val ALIASES = mapOf("h265" to "hevc", "avc" to "h264")

    /** The decoder profiles that can play this video, or null when any decoder for its codec will do. */
    fun profilesNeeded(codec: String?, bitDepth: Int?, isHdr: Boolean): Set<Int>? {
        // HDR is 10-bit whether the server says so or not.
        if ((bitDepth ?: if (isHdr) 10 else 8) <= 8) return null
        val name = codec?.lowercase() ?: return null
        return PROFILES[ALIASES[name] ?: name]
    }

    /** [listed]: the profiles a decoder lists; one that lists none is taken at its word. */
    fun decodes(needed: Set<Int>?, listed: Collection<Int>): Boolean = needed == null || listed.isEmpty() || listed.any { it in needed }
}
