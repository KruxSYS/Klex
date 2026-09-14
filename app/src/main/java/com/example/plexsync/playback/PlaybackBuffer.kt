package com.example.plexsync.playback

import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.exoplayer.upstream.DefaultAllocator

/**
 * Settings > Playback buffer. A stream buffers with the Standard or Large rules, picked each time a stream
 * is prepared (every load and track change stops and prepares), so a change applies from the next video
 * without rebuilding the player. Both share one allocator.
 *
 * - Standard: 5–20 s ahead, ~20 MB, as the app always did.
 * - Large: up to 60 s ahead and the last 15 s kept for skipping back, capped at a share of the app's memory
 *   (a SHIELD with 2 GB of RAM has a much smaller heap than one with 3 GB).
 *
 * ✅ The byte cap only applies past the 5 s minimum (prioritizeTimeOverSizeThresholds): with it applying below
 * too, a direct played 4K file (60-80 Mbps) stopped loading at ~2 s of buffer and kept rebuffering.
 */
@UnstableApi
class PlaybackBufferControl(private val useLarge: () -> Boolean) : LoadControl {

    // Trimmed when playback resets, so memory goes back between items.
    private val allocator = DefaultAllocator(true, 64 * 1024)

    private val standard: LoadControl = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(5_000, 20_000, 1_000, 2_000)
        .setTargetBufferBytes(20 * MB)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    private val large: LoadControl = DefaultLoadControl.Builder()
        .setAllocator(allocator)
        .setBufferDurationsMs(5_000, 60_000, 1_000, 2_000)
        .setTargetBufferBytes(largeTargetBytes())
        .setPrioritizeTimeOverSizeThresholds(true)
        .setBackBuffer(15_000, true)
        .build()

    @Volatile private var active: LoadControl = standard
    private var preparedWith: LoadControl? = null

    override fun onPrepared(playerId: PlayerId) {
        val wanted = if (useLarge()) large else standard
        val previous = preparedWith
        if (previous != null && previous !== wanted) previous.onReleased(playerId)
        active = wanted
        wanted.onPrepared(playerId)
        preparedWith = wanted
    }

    override fun onStopped(playerId: PlayerId) = active.onStopped(playerId)

    override fun onReleased(playerId: PlayerId) {
        active.onReleased(playerId)
        preparedWith = null
    }

    // ✅ The Parameters overload: it's the one ExoPlayer calls and DefaultLoadControl implements. Passing on an
    // older overload reached DefaultLoadControl's no-op default, so it never saw the selected tracks.
    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<out ExoTrackSelection?>
    ) = active.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun getAllocator(playerId: PlayerId): Allocator = allocator

    override fun getBackBufferDurationUs(playerId: PlayerId): Long = active.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: PlayerId): Boolean = active.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: LoadControl.Parameters): Boolean = active.shouldContinueLoading(parameters)

    override fun shouldContinuePreloading(
        playerId: PlayerId,
        timeline: Timeline,
        mediaPeriodId: MediaSource.MediaPeriodId,
        bufferedDurationUs: Long
    ): Boolean = active.shouldContinuePreloading(playerId, timeline, mediaPeriodId, bufferedDurationUs)

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean = active.shouldStartPlayback(parameters)

    private companion object {
        const val MB = 1024 * 1024

        /** A third of the app's heap, between 32 and 160 MB: media buffers live on the Java heap. */
        fun largeTargetBytes(): Int =
            (Runtime.getRuntime().maxMemory() / 3).coerceIn(32L * MB, 160L * MB).toInt()
    }
}
