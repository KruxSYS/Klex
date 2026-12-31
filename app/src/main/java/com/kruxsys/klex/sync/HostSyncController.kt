package com.kruxsys.klex.sync

import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.playback.NowPlaying
import com.kruxsys.klex.playback.PlaybackController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * HOST side of a room: broadcast what's playing every second, apply viewers' controls, and pace
 * the host so the slowest viewer can keep up.
 */
@UnstableApi
class HostSyncController(
    private val scope: CoroutineScope,
    private val session: SyncSession,
    private val socket: SyncSocket,
    private val playback: PlaybackController,
    private val nowPlaying: NowPlaying,
    private val currentServer: () -> PlexServer?,
    private val isPlayerVisible: () -> Boolean,
    /** A viewer stopped the room: close the player without broadcasting. */
    private val onRemoteStop: () -> Unit
) {
    private val player get() = playback.player
    private val isHosting get() = session.mode == SyncMode.HOST && socket.isOpen

    private var stateJob: Job? = null
    private var pacingJob: Job? = null
    private var pausedForCatchup = false

    // Dedupe: skip a state identical to the last one sent (same item, play state, 1s bucket).
    private var lastSentRatingKey: String? = null
    private var lastSentPlaying: Boolean? = null
    private var lastSentPosBucket = -1L

    /** Welcomed as host. A fresh room: the first state must go out even if nothing changed locally. */
    fun onJoined() {
        resetDedupe()
        // A new room has nobody to wait for yet; don't stay paused for the old room's viewers.
        if (pausedForCatchup) {
            pausedForCatchup = false
            if (isPlayerVisible() && !player.playWhenReady) player.play()
        }
        startStateLoop()
        startPacingLoop()
        if (isPlayerVisible()) sendStateNow()
    }

    /** Local playback started: announce it right away. */
    fun onPlaybackStarted() {
        if (session.mode != SyncMode.HOST) return
        startStateLoop()
        sendStateNow()
    }

    fun onPlaybackStopped() {
        pausedForCatchup = false
    }

    fun startStateLoop() {
        stateJob?.cancel()
        stateJob = scope.launch {
            while (isActive) {
                if (isHosting && isPlayerVisible()) sendStateNow()
                delay(1000)
            }
        }
    }

    /** ✅ onStop cancels the loops; bring back the ones a host still needs. */
    fun resumeLoopsIfNeeded() {
        if (!isHosting) return
        if (stateJob?.isActive != true) startStateLoop()
        if (pacingJob?.isActive != true) startPacingLoop()
    }

    /** Backgrounded: stop sending. */
    fun pauseLoops() {
        stateJob?.cancel()
        stateJob = null
        pacingJob?.cancel()
        pacingJob = null
    }

    /** No longer hosting. */
    fun stop() {
        pauseLoops()
        pausedForCatchup = false
    }

    fun sendStateNow() {
        val rk = nowPlaying.ratingKey
        // ✅ Intent, like the web host (!video.paused): a host that is only rebuffering (e.g. after
        // switching audio) must not pause the whole room.
        val playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
        val posBucket = playback.positionMs / 1000L // 1s buckets

        if (rk == lastSentRatingKey && playing == lastSentPlaying && posBucket == lastSentPosBucket) return
        // Only record what actually goes out, or a state skipped here would count as sent.
        val server = currentServer() ?: return
        lastSentRatingKey = rk
        lastSentPlaying = playing
        lastSentPosBucket = posBucket

        val media = SyncProtocol.hostMedia(rk, nowPlaying.type, nowPlaying.title, nowPlaying.meta, jellyfin = server.isJellyfin, emby = server.isEmby)
        socket.send(
            SyncProtocol.hostState(
                server = server,
                media = media,
                playing = playing,
                posMs = playback.positionMs,
                durMs = player.duration
            )
        )
    }

    /** The host stopped playback on purpose: stop the room and report that nothing is playing. */
    fun broadcastStop() {
        if (!isHosting) return
        socket.send(SyncProtocol.control("stop"))
        socket.send(SyncProtocol.hostStopped(currentServer()))
        resetDedupe()
    }

    /** A viewer's play / pause / seek / stop, relayed by the server. */
    fun onControl(action: String, posMs: Long) {
        when (action) {
            // ✅ Intent, not isPlaying: isPlaying is false while buffering, so a pause that
            // arrived mid-rebuffer was dropped and playback resumed once the buffer filled.
            "pause" -> if (player.playWhenReady) player.pause()
            "play" -> if (!player.playWhenReady) player.play()
            "seek" -> if (posMs >= 0) player.seekTo(posMs)
            "stop" -> onRemoteStop()
        }
        if (isPlayerVisible()) sendStateNow()
    }

    private fun resetDedupe() {
        lastSentRatingKey = null
        lastSentPlaying = null
        lastSentPosBucket = -1L
    }

    private fun startPacingLoop() {
        pacingJob?.cancel()
        pacingJob = scope.launch {
            while (isActive) {
                if (isHosting && isPlayerVisible()) applyPacing()
                delay(1000)
            }
        }
    }

    /**
     * Pause the host when the worst-lagging viewer is more than MAX_HOST_LEAD_MS behind *and*
     * struggling (buffering or under-buffered); resume once the lead drops under RESUME_LEAD_MS.
     */
    private fun applyPacing() {
        val clients = session.peers.values.filter { it.role == "client" }
        when (HostPacing.decide(player.isPlaying, pausedForCatchup, player.currentPosition, clients)) {
            HostPacing.Action.PAUSE -> {
                pausedForCatchup = true
                player.pause()
                Log.i(SyncProtocol.TAG, "PACING: pausing host")
            }
            HostPacing.Action.RESUME -> {
                pausedForCatchup = false
                player.play()
                Log.i(SyncProtocol.TAG, "PACING: resuming host")
            }
            HostPacing.Action.NONE -> {}
        }
    }

}

/** The host's pacing decision, kept free of the player so it can be tested. */
object HostPacing {
    enum class Action { NONE, PAUSE, RESUME }

    const val MAX_HOST_LEAD_MS = 8_000L
    const val RESUME_LEAD_MS = 3_000L
    const val MIN_CLIENT_BUFFER_MS = 4_000L

    fun decide(hostPlaying: Boolean, pausedForCatchup: Boolean, hostPosMs: Long, viewers: List<PeerRow>): Action {
        if (!hostPlaying && !pausedForCatchup) return Action.NONE

        // ✅ A viewer that hasn't reported yet has no place to wait for: it counted as being at 0:00 and held the host.
        val clients = viewers.filter { it.playbackState != "unknown" }

        // ✅ Nobody left to wait for: a host paused for catch-up resumes. This used to be an early
        // return on an empty roster, before this check, which left the host paused for good when
        // the last viewer left mid catch-up.
        if (clients.isEmpty()) return if (pausedForCatchup && !hostPlaying) Action.RESUME else Action.NONE

        val worst = clients.maxByOrNull { hostPosMs - it.posMs } ?: return Action.NONE
        val worstLead = hostPosMs - worst.posMs
        val bufferAhead = (worst.bufferedMs - worst.posMs).coerceAtLeast(0L)
        val struggling = worst.playbackState == "buffering" || bufferAhead < MIN_CLIENT_BUFFER_MS

        if (!pausedForCatchup && hostPlaying && worstLead > MAX_HOST_LEAD_MS && struggling) return Action.PAUSE

        if (pausedForCatchup && !hostPlaying) {
            val anyBuffering = clients.any { it.playbackState == "buffering" }
            if (!anyBuffering && worstLead < RESUME_LEAD_MS) return Action.RESUME
        }
        return Action.NONE
    }
}
