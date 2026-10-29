package com.example.plexsync.playback

import org.junit.Assert.assertEquals
import org.junit.Test

class SubtitleSizesTest {

    @Test
    fun textSizeFollowsThePlayerHeightOnly() {
        // Medium on a 1080 px player: Media3's default 5.33% of the height.
        assertEquals(1080 * 0.0533f, SubtitleSizes.textSizePx(1, 1080), 0.01f)
        assertEquals(2 * SubtitleSizes.textSizePx(1, 540), SubtitleSizes.textSizePx(1, 1080), 0.01f)
        assertEquals(0f, SubtitleSizes.textSizePx(1, 0), 0f)
    }

    @Test
    fun textSizeScalesBySetting() {
        val medium = SubtitleSizes.textSizePx(1, 1080)
        assertEquals(medium * 0.8f, SubtitleSizes.textSizePx(0, 1080), 0.01f)
        assertEquals(medium * 1.25f, SubtitleSizes.textSizePx(2, 1080), 0.01f)
        assertEquals(medium * 1.5f, SubtitleSizes.textSizePx(3, 1080), 0.01f)
        // Out of range is clamped.
        assertEquals(medium * 1.5f, SubtitleSizes.textSizePx(9, 1080), 0.01f)
        assertEquals(medium * 0.8f, SubtitleSizes.textSizePx(-1, 1080), 0.01f)
    }

    @Test
    fun burnSizeUnchangedForWidescreenNarrowerOrUnknown() {
        assertEquals(75, SubtitleSizes.burnPercent(1, 1920, 1080))
        assertEquals(75, SubtitleSizes.burnPercent(1, 3840, 2160))
        assertEquals(75, SubtitleSizes.burnPercent(1, 1440, 1080))
        assertEquals(75, SubtitleSizes.burnPercent(1, null, null))
        assertEquals(75, SubtitleSizes.burnPercent(1, 1920, 0))
        assertEquals(50, SubtitleSizes.burnPercent(0, 1280, 720))
    }

    /** Regression: burned subtitles on a scope film came out about a quarter smaller on screen. */
    @Test
    fun burnSizeCompensatesWideFrames() {
        // 2.4:1 → 75 × 2.4 / 1.778 ≈ 101, the same on-screen height as 75 on a 16:9 episode.
        assertEquals(101, SubtitleSizes.burnPercent(1, 1920, 800))
        assertEquals(101, SubtitleSizes.burnPercent(1, 3840, 1600))
        assertEquals(78, SubtitleSizes.burnPercent(1, 1920, 1040)) // 1.85:1
    }

    @Test
    fun burnSizeIsCapped() {
        assertEquals(194, SubtitleSizes.burnPercent(3, 2760, 1000)) // 2.76:1
        assertEquals(200, SubtitleSizes.burnPercent(3, 3200, 800)) // 4:1 would be 281
        assertEquals(125, SubtitleSizes.burnPercent(7, 1920, 1080))
    }
}
