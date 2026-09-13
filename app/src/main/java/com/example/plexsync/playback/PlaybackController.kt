package com.example.plexsync.playback

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.example.plexsync.PlexPlayback
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Owns the ExoPlayer and what Plex needs to hear about playback: /:/timeline progress reports and
 * the transcode session's lifecycle (stopped when leaving an item, kept alive while paused).
 */
@UnstableApi
class PlaybackController(
    context: Context,
    private val scope: CoroutineScope,
    private val clientId: String,
    private val isPlayerVisible: () -> Boolean
) {
    val player: ExoPlayer = buildPlayer(context)

    private var currentSpeed = 1f

    // Timeline target for the current item: set by startTimeline, cleared by stopTimeline.
    private var timelineBaseUrl: String? = null
    private var timelineToken: String? = null
    private var timelineSessionId: String? = null
    private var timelineRatingKey: String? = null
    private var timelineDurationMs: Long? = null

    private var timelineJob: Job? = null
    private var timelineSendJob: Job? = null
    private var lastTimelineSentAtUptime = 0L
    private var lastTranscodePingAtUptime = 0L

    private fun buildPlayer(context: Context): ExoPlayer {
        // Plex identity headers so the server treats us as a real client.
        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(10_000)
            .setDefaultRequestProperties(
                mapOf(
                    "X-Plex-Client-Identifier" to clientId,
                    "X-Plex-Product" to "PlexSync",
                    "X-Plex-Version" to "1.0",
                    "X-Plex-Platform" to "Android",
                    "X-Plex-Platform-Version" to (Build.VERSION.RELEASE ?: "0"),
                    "X-Plex-Device" to "AndroidTV",
                    "X-Plex-Model" to (Build.MODEL ?: "AndroidTV"),
                    "X-Plex-Device-Name" to (Build.MODEL ?: "AndroidTV"),
                    "Accept-Language" to "en-GB",
                    "User-Agent" to "PlexSync/1.0 (AndroidTV)"
                )
            )

        // allocator: controls how much memory ExoPlayer can allocate for buffering.
        // setTrimOnReset(true) helps it release memory more aggressively between items.
        val allocator = DefaultAllocator(true, 64 * 1024)

        // LoadControl caps, tuned for constrained TV hardware:
        val loadControl = DefaultLoadControl.Builder()
            .setAllocator(allocator)
            // These caps are the big win:
            .setBufferDurationsMs(
                5_000,   // min buffer
                20_000,  // max buffer ahead (time cap)
                1_000,   // start playback
                2_000    // resume after rebuffer
            )
            // Size cap (RAM). Keep modest for Android TV devices.
            .setTargetBufferBytes(20 * 1024 * 1024) // ~20MB
            .setPrioritizeTimeOverSizeThresholds(false) // lets byte cap matter
            .build()

        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()
    }

    // ------------------- media -------------------

    /** The stream URL for [meta] (always an HLS transcode, see PlexPlayback) and a label for it. */
    fun streamFor(server: PlexServer, meta: PlexPlaybackMeta): Pair<Uri, String> =
        PlexPlayback.chooseBestUri(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            meta = meta,
            clientId = clientId
        )

    /** The start position goes with the item, so there's no separate seek (and no seek event to echo). */
    fun load(uri: Uri, startPosMs: Long, playWhenReady: Boolean) {
        player.setMediaItem(MediaItem.fromUri(uri), startPosMs)
        player.prepare()
        player.playWhenReady = playWhenReady
    }

    fun stopAndClear() {
        player.stop()
        player.clearMediaItems()
    }

    fun setSpeed(speed: Float) {
        if (abs(currentSpeed - speed) < 0.01f) return
        currentSpeed = speed
        try {
            player.playbackParameters = PlaybackParameters(speed)
        } catch (_: Throwable) {
            // ignore
        }
    }

    fun release() {
        try {
            player.stop()
            player.clearMediaItems()
            player.release()
        } catch (_: Throwable) {}
    }

    // ------------------- Plex timeline + transcode session -------------------

    fun startTimeline(server: PlexServer, meta: PlexPlaybackMeta) {
        val ratingKey = meta.ratingKey

        // Switching items: release the previous item's transcoder on the server.
        val prevKey = timelineRatingKey
        val prevBase = timelineBaseUrl
        val prevToken = timelineToken
        if (prevKey != null && prevKey != ratingKey && prevBase != null && prevToken != null) {
            PlexPlayback.stopTranscode(prevBase, prevToken, clientId, prevKey)
        }

        timelineBaseUrl = server.baseUrl
        timelineToken = server.accessToken
        timelineSessionId = PlexPlayback.sessionIdForRatingKey(ratingKey)
        timelineRatingKey = ratingKey
        timelineDurationMs = meta.durationMs

        startTicker()
    }

    /** ✅ onStop cancels the ticker; bring it back if an item is still showing. */
    fun resumeTimelineIfNeeded() {
        if (isPlayerVisible() && timelineRatingKey != null && timelineJob?.isActive != true) startTicker()
    }

    /** Backgrounded: stop the periodic reports (the item stays set). */
    fun pauseTimeline() {
        timelineJob?.cancel()
        timelineJob = null
        timelineSendJob?.cancel()
        timelineSendJob = null
    }

    fun stopTimeline(sendStop: Boolean) {
        timelineJob?.cancel()
        timelineJob = null

        // ✅ The final report runs on a scope that outlives this screen. It used to be queued and
        // then cancelled straight away, so Plex never saved where playback stopped.
        if (sendStop) sendStoppedTimeline()

        timelineSendJob?.cancel()
        timelineSendJob = null
        lastTimelineSentAtUptime = 0L

        // Release the transcoder; otherwise it runs on the server until Plex times it out.
        val base = timelineBaseUrl
        val token = timelineToken
        val ratingKey = timelineRatingKey
        if (base != null && token != null && ratingKey != null) {
            PlexPlayback.stopTranscode(base, token, clientId, ratingKey)
        }

        timelineBaseUrl = null
        timelineToken = null
        timelineSessionId = null
        timelineRatingKey = null
        timelineDurationMs = null
    }

    /** Report the current state to Plex now (rate-limited). */
    fun reportTimelineNow() {
        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return
        if (!isPlayerVisible()) return

        // ✅ throttle: don't spam Plex
        val now = SystemClock.uptimeMillis()
        if (now - lastTimelineSentAtUptime < TIMELINE_MIN_INTERVAL_MS) return
        lastTimelineSentAtUptime = now

        // single-flight
        timelineSendJob?.cancel()
        timelineSendJob = scope.launch(Dispatchers.Main.immediate) {
            // ✅ Snapshot player state on the main thread only
            val playbackState = player.playbackState
            val isPlaying = player.isPlaying
            val timeMs = player.currentPosition.coerceAtLeast(0L)
            val duration = timelineDurationMs ?: player.duration.takeIf { it > 0L }
            val speed = try { player.playbackParameters.speed } catch (_: Throwable) { 1.0f }

            val state = when {
                playbackState == Player.STATE_BUFFERING -> "buffering"
                isPlaying -> "playing"
                else -> "paused"
            }

            // ✅ Network on IO using only captured primitives
            withContext(Dispatchers.IO) {
                try {
                    PlexPlayback.sendTimeline(
                        serverBaseUrl = base,
                        token = token,
                        clientId = clientId,
                        sessionId = sessionId,
                        ratingKey = ratingKey,
                        state = state,
                        timeMs = timeMs,
                        durationMs = duration,
                        playbackRate = speed,
                        volume = 100,
                        isMuted = false
                    )
                } catch (_: Throwable) {
                    // ignore
                }
            }
        }
    }

    private fun startTicker() {
        timelineJob?.cancel()
        timelineJob = scope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                if (isPlayerVisible()) {
                    reportTimelineNow()
                    keepTranscodeAliveIfPaused()
                }
                delay(5000)
            }
        }
    }

    private fun sendStoppedTimeline() {
        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return

        PlexPlayback.sendTimelineInBackground(
            serverBaseUrl = base,
            token = token,
            clientId = clientId,
            sessionId = sessionId,
            ratingKey = ratingKey,
            state = "stopped",
            timeMs = player.currentPosition.coerceAtLeast(0L),
            durationMs = timelineDurationMs ?: player.duration.takeIf { it > 0L }
        )
    }

    /** Plex reaps idle transcode sessions, which would kill playback for a paused viewer. */
    private fun keepTranscodeAliveIfPaused() {
        if (player.playWhenReady) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTranscodePingAtUptime < TRANSCODE_KEEPALIVE_MS) return
        lastTranscodePingAtUptime = now

        val base = timelineBaseUrl ?: return
        val token = timelineToken ?: return
        val ratingKey = timelineRatingKey ?: return
        PlexPlayback.pingTranscode(base, token, clientId, ratingKey)
    }

    private companion object {
        const val TIMELINE_MIN_INTERVAL_MS = 1200L
        const val TRANSCODE_KEEPALIVE_MS = 20_000L
    }
}
