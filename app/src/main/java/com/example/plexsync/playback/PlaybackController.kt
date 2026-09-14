package com.example.plexsync.playback

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.common.MimeTypes
import com.example.plexsync.AppPrefs
import com.example.plexsync.PlexApi
import com.example.plexsync.PlexPlayback
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import com.example.plexsync.PlexStream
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
    private val api: PlexApi,
    private val prefs: AppPrefs,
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
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(30_000)
            .build()
    }

    // ------------------- media -------------------

    /** How subtitles reach the picture for the current item (webui transcode.js subtitleMode). */
    sealed interface SubtitleChoice {
        val streamId: String?

        data object Off : SubtitleChoice {
            override val streamId: String? get() = null
        }

        /** Drawn into the video by the transcoder (any subtitle format; needs a new session). */
        data class Burn(override val streamId: String) : SubtitleChoice

        /** An external text file ExoPlayer loads beside the stream; the transcode itself carries none. */
        data class Sidecar(
            override val streamId: String,
            val url: String,
            val mimeType: String,
            val language: String?
        ) : SubtitleChoice
    }

    var subtitleChoice: SubtitleChoice = SubtitleChoice.Off
        private set

    /** The audio stream the transcode is built with; null lets Plex use the part's selection. */
    var audioStreamId: String? = null
        private set

    private var currentServer: PlexServer? = null
    private var currentMeta: PlexPlaybackMeta? = null

    /** The stream URL for [meta] (always an HLS transcode, see PlexPlayback) and a label for it. */
    fun streamFor(server: PlexServer, meta: PlexPlaybackMeta): Pair<Uri, String> {
        if (meta.ratingKey != currentMeta?.ratingKey) {
            // ✅ A new item starts from the viewer's remembered choices, never Plex's automatic pick.
            audioStreamId = pickAudio(meta)?.id
            subtitleChoice = pickSubtitle(meta)?.let { subtitleChoiceFor(it, server) } ?: SubtitleChoice.Off
        }
        currentServer = server
        currentMeta = meta
        return buildStreamUri(server, meta)
    }

    private fun buildStreamUri(server: PlexServer, meta: PlexPlaybackMeta): Pair<Uri, String> {
        val quality = Qualities.byId(prefs.qualityId)
        return PlexPlayback.chooseBestUri(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            meta = meta,
            clientId = clientId,
            audioStreamId = audioStreamId,
            // Only a burned subtitle is the transcoder's job; off and sidecar both mean "none".
            subtitleStreamId = (subtitleChoice as? SubtitleChoice.Burn)?.streamId ?: "0",
            subtitles = if (subtitleChoice is SubtitleChoice.Burn) "burn" else "none",
            videoResolution = quality.videoResolution,
            maxVideoBitrateKbps = quality.maxVideoBitrateKbps
        )
    }

    /** The remembered audio language if this file has it, otherwise what Plex marks selected/default. */
    private fun pickAudio(meta: PlexPlaybackMeta): PlexStream? {
        val audio = meta.streams.filter { it.streamType == PlexStream.AUDIO }
        val lang = prefs.audioLanguage
        return audio.firstOrNull { lang != null && it.matchesLanguage(lang) }
            ?: audio.firstOrNull { it.selected }
            ?: audio.firstOrNull { it.isDefault }
            ?: audio.firstOrNull()
    }

    /** Subtitles only when the viewer turned them on, in their language; otherwise none. */
    private fun pickSubtitle(meta: PlexPlaybackMeta): PlexStream? {
        if (!prefs.subtitlesOn) return null
        val subs = meta.streams.filter { it.streamType == PlexStream.SUBTITLE }
        val lang = prefs.subtitleLanguage ?: return subs.firstOrNull { !it.forced }
        val inLanguage = subs.filter { it.matchesLanguage(lang) }
        return inLanguage.firstOrNull { !it.forced } ?: inLanguage.firstOrNull()
    }

    /** How [stream] would be shown for the current item: a sidecar file when possible, else burned in. */
    fun subtitleChoiceFor(stream: PlexStream?): SubtitleChoice? {
        if (stream == null) return SubtitleChoice.Off
        return currentServer?.let { subtitleChoiceFor(stream, it) }
    }

    private fun subtitleChoiceFor(stream: PlexStream, server: PlexServer): SubtitleChoice {
        val key = stream.key
        val mime = sidecarMimeType(stream)
        if (key == null || mime == null) return SubtitleChoice.Burn(stream.id)
        val url = server.baseUrl.trimEnd('/') + key + (if ('?' in key) "&" else "?") + "X-Plex-Token=" + server.accessToken
        return SubtitleChoice.Sidecar(stream.id, url, mime, stream.languageKey)
    }

    private var loadJob: Job? = null
    private var pendingStartMs = 0L
    private var pendingPlayWhenReady = true

    /**
     * Start [uri] at [startPosMs]. The start position goes with the item, so there's no separate
     * seek (and no seek event to echo). Plex needs a transcode decision for the session first, so
     * the item is handed to the player once that request returns; a newer load replaces a pending one.
     */
    fun load(uri: Uri, startPosMs: Long, playWhenReady: Boolean) {
        val item = buildMediaItem(uri)
        val textDisabled = subtitleChoice !is SubtitleChoice.Sidecar

        // Stop what's playing now: its transcode may already be stopped, and it must not raise an
        // error (or keep talking) while the new stream is being prepared.
        player.stop()

        pendingStartMs = startPosMs
        pendingPlayWhenReady = playWhenReady
        loadJob?.cancel()
        loadJob = scope.launch(Dispatchers.Main.immediate) {
            val server = currentServer
            val partId = currentMeta?.partId
            val audioId = audioStreamId
            val subtitleId = subtitleChoice.streamId ?: "0"
            val code = withContext(Dispatchers.IO) {
                // ✅ Plex burns whichever subtitle is stored as selected on the part, even with
                // subtitles=none, so the selection is saved first (as webui does before every start).
                if (server != null && partId != null) {
                    try {
                        api.setPartStreams(server.baseUrl, server.accessToken, partId, audioId, subtitleId)
                    } catch (t: Throwable) {
                        Log.w("PlexPlayback", "Part stream selection failed; relying on transcode params", t)
                    }
                }
                PlexPlayback.requestDecision(uri, clientId)
            }
            if (code !in 200..299) Log.w("PlexPlayback", "Transcode decision returned $code; starting anyway")

            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                // Only a sidecar is a text track. Burned subtitles are part of the picture, and any text
                // rendition the transcoder still exposes must never show on its own.
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, textDisabled)
                .build()
            player.setMediaItem(item, startPosMs)
            player.prepare()
            player.playWhenReady = playWhenReady
        }
    }

    private fun buildMediaItem(uri: Uri): MediaItem {
        val builder = MediaItem.Builder().setUri(uri)
        (subtitleChoice as? SubtitleChoice.Sidecar)?.let { s ->
            builder.setSubtitleConfigurations(
                listOf(
                    MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                        .setMimeType(s.mimeType)
                        .setLanguage(s.language)
                        .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                        .build()
                )
            )
        }
        return builder.build()
    }

    /**
     * Switch audio and/or subtitles by reloading the current item at the current position.
     * Plex fixes the audio track and burned subtitles when a transcode session starts, so changing
     * either gets a fresh session (the old transcoder is stopped); off <-> sidecar keeps the session.
     */
    fun changeTracks(audioStreamId: String? = this.audioStreamId, choice: SubtitleChoice = subtitleChoice) {
        val newSession = audioStreamId != this.audioStreamId ||
                choice is SubtitleChoice.Burn || subtitleChoice is SubtitleChoice.Burn
        this.audioStreamId = audioStreamId
        subtitleChoice = choice
        restartStream(newSession)
    }

    /** Rebuild the stream at the quality now in prefs; Plex fixes quality when a session starts. */
    fun changeQuality() = restartStream(newSession = true)

    private fun restartStream(newSession: Boolean) {
        val server = currentServer ?: return
        val meta = currentMeta ?: return
        // While a load waits for its decision the player is stopped and empty, so take the pending start.
        val pending = loadJob?.isActive == true
        val position = if (pending) pendingStartMs else player.currentPosition.coerceAtLeast(0L)
        val playWhenReady = if (pending) pendingPlayWhenReady else player.playWhenReady

        if (newSession) {
            // Dropping the session id stops the old transcoder and makes chooseBestUri mint a new one.
            PlexPlayback.stopTranscode(server.baseUrl, server.accessToken, clientId, meta.ratingKey)
            timelineSessionId = PlexPlayback.sessionIdForRatingKey(meta.ratingKey)
        }
        val (uri, _) = buildStreamUri(server, meta)
        load(uri, position, playWhenReady)
    }

    /** Keep the up-to-date stream selection (e.g. after picking audio) for later rebuilds. */
    fun updateMeta(meta: PlexPlaybackMeta) {
        if (meta.ratingKey == currentMeta?.ratingKey) currentMeta = meta
    }

    fun stopAndClear() {
        loadJob?.cancel()
        loadJob = null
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
        loadJob?.cancel()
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

    companion object {
        private const val TIMELINE_MIN_INTERVAL_MS = 1200L
        private const val TRANSCODE_KEEPALIVE_MS = 20_000L

        /**
         * A subtitle ExoPlayer can load as a file instead of the transcoder drawing it. Plain text
         * formats only, as in webui TEXT_SUBTITLE_CODECS: styled ASS/SSA and image subtitles burn in.
         */
        fun sidecarMimeType(stream: PlexStream): String? {
            if (stream.key == null) return null
            return when (stream.codec) {
                "srt", "subrip" -> MimeTypes.APPLICATION_SUBRIP
                "vtt", "webvtt" -> MimeTypes.TEXT_VTT
                else -> null
            }
        }
    }
}
