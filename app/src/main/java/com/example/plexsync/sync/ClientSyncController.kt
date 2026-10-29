package com.example.plexsync.sync

import android.os.SystemClock
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.example.plexsync.PlexApi
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import com.example.plexsync.playback.NowPlaying
import com.example.plexsync.playback.PlaybackController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlin.math.abs

/**
 * CLIENT side of a room: follow the host's item and position, and send the viewer's own
 * play / pause / seek to the room.
 *
 * Echo suppression: any player change made because of a network message runs inside an
 * [applyingRemoteFor] window, so the player events it causes aren't re-broadcast as local actions.
 */
@UnstableApi
class ClientSyncController(
    private val scope: CoroutineScope,
    private val session: SyncSession,
    private val socket: SyncSocket,
    private val playback: PlaybackController,
    private val nowPlaying: NowPlaying,
    private val api: PlexApi,
    private val ui: Ui
) {
    interface Ui {
        val isPlayerVisible: Boolean

        /** The server the host named, among the servers this account can see. */
        fun findServer(serverId: String): PlexServer?

        /** Only used when the host didn't name a server. */
        val fallbackServer: PlexServer?

        fun setStatus(text: String)
        fun statusLine(): String

        fun startSyncedPlayback(
            server: PlexServer,
            meta: PlexPlaybackMeta,
            ratingKey: String,
            type: String?,
            startPosMs: Long,
            startPlaying: Boolean
        )

        /** The host stopped: close the player without broadcasting anything. */
        fun stopPlayerForRemote()
    }

    private val player get() = playback.player
    private val isClient get() = session.mode == SyncMode.CLIENT

    // ------------------- echo guards -------------------
    private var applyingRemoteUntilUptime = 0L
    private var suppressPlayingUntilUptime = 0L
    private var lastPlaying: Boolean? = null

    fun applyingRemoteFor(ms: Long) {
        applyingRemoteUntilUptime = SystemClock.uptimeMillis() + ms
    }

    fun isApplyingRemote(): Boolean = SystemClock.uptimeMillis() < applyingRemoteUntilUptime

    // ------------------- drift correction -------------------
    private var lastHardSeekAtUptime = 0L
    private var ignoreDriftUntilUptime = 0L

    // ------------------- media switch -------------------
    private var switchJob: Job? = null
    private var pendingRatingKey: String? = null

    private var stateJob: Job? = null

    fun setSpeed(speed: Float) = playback.setSpeed(speed.coerceIn(1f - DriftPolicy.NUDGE_MAX, 1f + DriftPolicy.NUDGE_MAX))

    fun resetSpeed() = setSpeed(1f)

    // ------------------- telemetry -------------------

    fun startStateLoop() {
        stateJob?.cancel()
        stateJob = scope.launch {
            while (isActive) {
                if (isClient && socket.isOpen && ui.isPlayerVisible) {
                    socket.send(
                        SyncProtocol.clientState(
                            posMs = player.currentPosition,
                            bufferedMs = player.bufferedPosition,
                            playing = player.isPlaying,
                            playbackState = playbackStateName()
                        )
                    )
                }
                delay(1000)
            }
        }
    }

    // Same vocabulary as the web viewer; host pacing keys off "buffering".
    private fun playbackStateName(): String = when (player.playbackState) {
        Player.STATE_BUFFERING -> "buffering"
        Player.STATE_ENDED -> "ended"
        Player.STATE_READY -> if (player.isPlaying) "playing" else "paused"
        else -> "paused"
    }

    /** ✅ onStop cancels the loop; bring it back if we're still in a room. */
    fun resumeLoopsIfNeeded() {
        if (isClient && socket.isOpen && stateJob?.isActive != true) startStateLoop()
    }

    fun pauseLoops() {
        stateJob?.cancel()
        stateJob = null
    }

    /** Left the room. */
    fun reset() {
        switchJob?.cancel()
        switchJob = null
        pendingRatingKey = null
        pauseLoops()
        resetSpeed()
    }

    // ------------------- host → us -------------------

    /** A host state from a `sync` (with its hostClock) or a raw `state` (hostClock 0). */
    fun onHostState(state: JSONObject, hostClock: Long) {
        session.lastHostState = state
        socket.clock.lastHostClock = hostClock
        applyRemoteSync(state)
    }

    /** Reset per-item state; called as a synced item starts playing. */
    fun prepareForSyncedItem() {
        lastPlaying = null
        resetSpeed()
        ignoreDriftUntilUptime = SystemClock.uptimeMillis() + IGNORE_DRIFT_AFTER_LOAD_MS
    }

    /** Another peer's control, relayed by the server. */
    fun onRemoteControl(action: String, posMs: Long) {
        when (action) {
            "pause" -> {
                applyingRemoteFor(600)
                // Intent, not isPlaying (false while buffering): see HostSyncController.onControl.
                if (player.playWhenReady) player.pause()
            }
            "play" -> {
                applyingRemoteFor(600)
                if (!player.playWhenReady) player.play()
            }
            "seek" -> if (posMs >= 0) {
                applyingRemoteFor(1200)
                resetSpeed()
                player.seekTo(posMs)
            }
            "stop" -> {
                applyingRemoteFor(1200)
                if (ui.isPlayerVisible) ui.stopPlayerForRemote()
            }
        }
    }

    private fun applyRemoteSync(state: JSONObject) {
        val rk = SyncProtocol.extractRatingKey(state)

        if (rk.isNullOrBlank()) {
            switchJob?.cancel()
            pendingRatingKey = null
            if (ui.isPlayerVisible) {
                applyingRemoteFor(1200)
                ui.stopPlayerForRemote()
            }
            if (!ui.isPlayerVisible) ui.setStatus(ui.statusLine())
            return
        }

        // ✅ Host changed item (next episode, new pick): load it instead of seeking the old one.
        if (!ui.isPlayerVisible || rk != nowPlaying.ratingKey) {
            startMedia(state, rk)
            return
        }

        if (isApplyingRemote()) return

        val playing = state.optBoolean("playing", false)
        val posMs = state.optLong("posMs", -1L)

        // Compare intent, not isPlaying: a buffering player is not "playing" but must not be re-played.
        if (playing != player.playWhenReady) {
            applyingRemoteFor(600)
            player.playWhenReady = playing
        }

        if (posMs < 0) {
            resetSpeed()
            return
        }

        // The position is meaningless while the stream is (re)loading; correcting now would just
        // stack seeks on top of the rebuffer.
        if (player.playbackState != Player.STATE_READY) {
            resetSpeed()
            return
        }

        val now = SystemClock.uptimeMillis()
        if (now < ignoreDriftUntilUptime) {
            resetSpeed()
            return
        }

        // Aim at where the host is now, not where it was when the server stamped this sync.
        val target = socket.clock.projectHostPos(posMs, playing)
        when (val d = DriftPolicy.decide(target, player.currentPosition, playing, now, lastHardSeekAtUptime)) {
            is DriftPolicy.Decision.Seek -> {
                lastHardSeekAtUptime = now
                ignoreDriftUntilUptime = now + IGNORE_DRIFT_AFTER_SEEK_MS
                resetSpeed()
                applyingRemoteFor(600)
                player.seekTo(d.toMs)
            }
            is DriftPolicy.Decision.Rate -> setSpeed(d.speed)
            DriftPolicy.Decision.Hold -> resetSpeed()
        }
    }

    /**
     * ✅ Load the host's media, or switch to it when the host changed item (e.g. next episode).
     * Single-flight per ratingKey: repeated syncs for the item already loading are ignored, and a
     * newer ratingKey cancels an older load.
     */
    private fun startMedia(state: JSONObject, ratingKey: String) {
        if (!isClient) return
        if (ratingKey == pendingRatingKey && switchJob?.isActive == true) return

        val hostServerId = state.optJSONObject("source")?.str("serverId")
        // ✅ No fallback when the host named a server: the same ratingKey on another server is a different item.
        val server = if (hostServerId != null) ui.findServer(hostServerId) else ui.fallbackServer
        if (server == null) {
            ui.setStatus(
                if (hostServerId != null) "Sync: You don't have access to the host's Plex server"
                else "Sync: Can't find Plex server for host"
            )
            return
        }

        val switching = ui.isPlayerVisible
        Log.i(SyncProtocol.TAG, "media ${if (switching) "switch" else "start"} ${nowPlaying.ratingKey ?: "(none)"} -> $ratingKey")

        switchJob?.cancel()
        pendingRatingKey = ratingKey

        // Stop the old item talking over the load; guarded so it is not echoed as a local pause.
        applyingRemoteFor(2500)
        if (switching) {
            resetSpeed()
            player.pause()
        }

        switchJob = scope.launch {
            try {
                ui.setStatus(if (switching) "Sync: Host changed media, loading..." else "Sync: Starting host media...")

                val meta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, ratingKey)
                }
                if (!isClient || pendingRatingKey != ratingKey) return@launch

                // Act on the freshest host state: the metadata fetch can take a while.
                val latest = session.lastHostState?.takeIf { SyncProtocol.extractRatingKey(it) == ratingKey } ?: state
                val latestPlaying = latest.optBoolean("playing", false)

                applyingRemoteFor(2500)
                ui.startSyncedPlayback(
                    server = server,
                    meta = meta,
                    ratingKey = ratingKey,
                    type = SyncProtocol.extractType(latest) ?: meta.type,
                    startPosMs = socket.clock.projectHostPos(latest.optLong("posMs", 0L).coerceAtLeast(0L), latestPlaying),
                    startPlaying = latestPlaying
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Sync start failed", t)
                ui.setStatus("Sync start failed: ${t.message ?: "(no message)"}")
            } finally {
                if (pendingRatingKey == ratingKey) pendingRatingKey = null
            }
        }
    }

    // ------------------- us → room -------------------

    /**
     * The player's play intent changed at the user's request (reason USER_REQUEST).
     * ✅ Intent, not isPlaying: buffering flips isPlaying, which used to broadcast a pause to the
     * whole room every time this client rebuffered.
     */
    fun onLocalPlayWhenReadyChanged(playWhenReady: Boolean) {
        // Track every change, including remotely-applied ones, so the next local press compares
        // against what the player is actually doing.
        val prev = lastPlaying
        lastPlaying = playWhenReady

        if (!isClient) return
        if (!ui.isPlayerVisible) return
        if (isApplyingRemote()) return
        if (SystemClock.uptimeMillis() < suppressPlayingUntilUptime) return
        if (prev == playWhenReady) return

        suppressPlayingUntilUptime = SystemClock.uptimeMillis() + 500
        sendControl(if (playWhenReady) "play" else "pause", null)
    }

    /** The user seeked locally. Returns true if it was sent to the room. */
    fun onLocalSeek(): Boolean {
        if (!isClient || isApplyingRemote()) return false
        sendControl("seek", player.currentPosition)
        return true
    }

    private fun sendControl(action: String, posMs: Long?) {
        if (!isClient) return
        socket.send(SyncProtocol.control(action, posMs, session.lastStateV))
    }

    private companion object {
        const val IGNORE_DRIFT_AFTER_LOAD_MS = 1200L
        const val IGNORE_DRIFT_AFTER_SEEK_MS = 1000L
    }
}

/**
 * What a client does about drift from the host (webui applyDrift), kept free of the player so it
 * can be tested: only a large gap justifies a seek, and seeks are rate-limited; a small drift gets
 * a slight rate change, ramping to full strength at the seek threshold.
 */
object DriftPolicy {
    // Tuned to match the web player (webui/js/config.js)
    const val DRIFT_SEEK_MS = 1200L
    const val DRIFT_NUDGE_MS = 300L
    const val NUDGE_MAX = 0.08f
    const val SEEK_COOLDOWN_MS = 1500L

    sealed class Decision {
        data class Seek(val toMs: Long) : Decision()
        data class Rate(val speed: Float) : Decision()
        object Hold : Decision()
    }

    fun decide(targetMs: Long, currentMs: Long, playing: Boolean, nowMs: Long, lastSeekAtMs: Long): Decision {
        val driftMs = targetMs - currentMs
        val absDrift = abs(driftMs)
        if (absDrift >= DRIFT_SEEK_MS && nowMs - lastSeekAtMs > SEEK_COOLDOWN_MS) return Decision.Seek(targetMs)
        if (playing && absDrift >= DRIFT_NUDGE_MS) {
            val mag = (absDrift.toFloat() / DRIFT_SEEK_MS).coerceIn(0f, 1f) * NUDGE_MAX
            return Decision.Rate(if (driftMs > 0) 1f + mag else 1f - mag)
        }
        return Decision.Hold
    }
}
