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
}
