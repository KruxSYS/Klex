package com.example.plexsync

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.paging.LoadState
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import androidx.media3.common.util.Util
import androidx.media3.common.C

@UnstableApi
class PlexLibraryActivity : AppCompatActivity() {

    // ------------------- EXISTING UI -------------------
    private lateinit var alphaBar: RecyclerView
    private lateinit var alphaAdapter: AlphaAdapter
    private lateinit var drawer: DrawerLayout
    private lateinit var status: TextView

    private var returnToEpisodePickerOnExit: Boolean = false

    private lateinit var serversList: RecyclerView
    private lateinit var sectionsList: RecyclerView
    private lateinit var grid: RecyclerView

    private lateinit var playerView: PlayerView
    private lateinit var playerContainer: View
    private lateinit var player: ExoPlayer
    private lateinit var plexToken: String
    private lateinit var api: PlexApi
    private lateinit var repo: PlexRepository

    private lateinit var serversAdapter: SidebarAdapter<PlexServer>
    private lateinit var sectionsAdapter: SidebarAdapter<PlexSection>
    private lateinit var mediaAdapter: MediaPagingAdapter

    private var selectedServer: PlexServer? = null
    private var selectedSection: PlexSection? = null

    private var nextEpisodeRatingKey: String? = null
    private var nextEpisodeForRatingKey: String? = null // which item nextEpisodeRatingKey was resolved for
    private var nextEpisodeJob: Job? = null
    private var autoAdvancing = false

    private var pagingJob: Job? = null
    private var lastPlayedGridPos: Int = RecyclerView.NO_POSITION
    private var syncSelfId: String? = null

    private lateinit var pickOverlay: View
    private lateinit var pickTitle: TextView
    private lateinit var pickSubtitle: TextView
    private lateinit var pickList: RecyclerView
    private lateinit var pickAdapter: PickListAdapter

    private var pickMode: String? = null // "seasons" or "episodes" or "hosts"
    private var pickReturnFocus: View? = null
    private var pickedShow: PlexMediaItem? = null
    private var pickedSeason: PlexSeason? = null
    private var returnToShowPicker: Boolean = false
    private var lastShowRatingKey: String? = null
    private var lastShowTitle: String? = null
    private var lastPickedEpisodeRatingKey: String? = null
    private var lastPickedSeasonRatingKey: String? = null
    private var launchingChildActivity = false

    private var currentSeriesTitle: String? = null
    private var currentSeasonIndex: Int? = null
    private var currentEpisodeIndex: Int? = null
    private var currentEpisodeTitle: String? = null

    private val SEEK_STEP_MS = 30_000L
    private var lastGridFocusedPos: Int = RecyclerView.NO_POSITION
    private var libraryChangedOnThisClose: Boolean = false
    private var clientStateJob: Job? = null

    // Client drift correction, tuned to match the web player (webui/js/config.js)
    private val DRIFT_NUDGE_MS = 300L
    private val NUDGE_MAX = 0.08f
    private val SEEK_COOLDOWN_MS = 1500L
    private val IGNORE_DRIFT_AFTER_LOAD_MS = 1200L
    private val IGNORE_DRIFT_AFTER_SEEK_MS = 1000L
    private var lastSyncStateV: Int = -1
    private var lastHardSeekAtUptime = 0L
    private var ignoreDriftUntilUptime = 0L

    // Server clock estimate from ping/pong (webui/js/sync.js)
    private val CLOCK_PING_MS = 5000L
    private val CLOCK_SAMPLES_MAX = 9
    private val clockSamples = ArrayDeque<LongArray>() // [offsetMs, rttMs]
    private var clockOffsetMs = 0L
    private var clockRttMs = 0L
    private var clockJob: Job? = null
    private var lastSyncHostClock = 0L

    private var timelineJob: Job? = null

    private var timelineServerBaseUrl: String? = null
    private var timelineToken: String? = null
    private var timelineClientId: String? = null
    private var timelineSessionId: String? = null
    private var timelineRatingKey: String? = null
    private var timelineDurationMs: Long? = null

    private var currentClientSpeed: Float = 1.0f

    private var timelineSendJob: Job? = null
    private var lastTimelineSentAtUptime: Long = 0L
    private var lastTranscodePingAtUptime: Long = 0L
    private val TRANSCODE_KEEPALIVE_MS = 20_000L
    private val TIMELINE_MIN_INTERVAL_MS = 1200L // don’t spam plex

    // client play/pause spam protection
    private var lastClientPlaying: Boolean? = null
    private var suppressClientPlayingUntilUptime: Long = 0L
    private fun suppressClientPlayingFor(ms: Long) {
        suppressClientPlayingUntilUptime = android.os.SystemClock.uptimeMillis() + ms
    }
    private fun isSuppressClientPlaying(): Boolean {
        return android.os.SystemClock.uptimeMillis() < suppressClientPlayingUntilUptime
    }

    private fun setClientSpeed(speed: Float) {
        val s = speed.coerceIn(1f - NUDGE_MAX, 1f + NUDGE_MAX)
        if (kotlin.math.abs(currentClientSpeed - s) < 0.01f) return
        currentClientSpeed = s
        try {
            player.playbackParameters = PlaybackParameters(s)
        } catch (_: Throwable) {
            // ignore
        }
    }

    private fun resetClientSpeed() {
        setClientSpeed(1.0f)
    }

    // ------------------- SERVER CLOCK -------------------
    // The server stamps each sync with hostClock; posMs is correct as of that instant, so a viewer
    // that plays it verbatim runs late by the delivery delay. Estimate the clock offset from
    // ping/pong (rolling median of the low-RTT half) and aim at where the host is *now*.

    private fun addClockSample(sentTs: Long, serverTime: Long) {
        val rtt = (System.currentTimeMillis() - sentTs).coerceAtLeast(0L)
        val offset = serverTime - (sentTs + rtt / 2)
        clockSamples.addLast(longArrayOf(offset, rtt))
        while (clockSamples.size > CLOCK_SAMPLES_MAX) clockSamples.removeFirst()

        val best = clockSamples.sortedBy { it[1] }.take(maxOf(1, (clockSamples.size + 1) / 2))
        clockOffsetMs = median(best.map { it[0] })
        clockRttMs = median(best.map { it[1] })
    }

    private fun median(xs: List<Long>): Long {
        if (xs.isEmpty()) return 0L
        val s = xs.sorted()
        val mid = s.size / 2
        return if (s.size % 2 == 1) s[mid] else (s[mid - 1] + s[mid]) / 2
    }

    private fun resetClock() {
        clockSamples.clear()
        clockOffsetMs = 0L
        clockRttMs = 0L
        lastSyncHostClock = 0L
    }

    private fun startClockLoop() {
        clockJob?.cancel()
        clockJob = lifecycleScope.launch {
            // A few quick samples first so the first sync is already compensated.
            repeat(3) { sendClockPing(); delay(400) }
            while (isActive) {
                sendClockPing()
                delay(CLOCK_PING_MS)
            }
        }
    }

    private fun stopClockLoop() {
        clockJob?.cancel()
        clockJob = null
    }

    private fun sendClockPing() {
        // Sent directly, never queued: a ping delivered late would poison the estimate.
        val ws = okWs ?: return
        if (!syncConnected) return
        try {
            ws.send(JSONObject().apply {
                put("t", "ping")
                put("ts", System.currentTimeMillis())
            }.toString())
        } catch (_: Throwable) {}
    }

    /** Where the host is right now, as opposed to when the server built the sync (webui projectedHostPos). */
    private fun projectedHostPos(posMs: Long, playing: Boolean): Long {
        if (!playing) return posMs
        val age = if (lastSyncHostClock > 0L) {
            System.currentTimeMillis() - (lastSyncHostClock - clockOffsetMs)
        } else {
            clockRttMs / 2
        }
        // Guard against a bad clock estimate producing an absurd projection.
        return posMs + age.coerceIn(0L, 5000L)
    }

    // swallow DPAD after drawer close
    private var swallowDpadUntilUptime: Long = 0L
    private fun swallowDpadFor(ms: Long) {
        swallowDpadUntilUptime = android.os.SystemClock.uptimeMillis() + ms
    }
    private fun shouldSwallowDpad(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (!isDpadKey(event.keyCode)) return false
        return android.os.SystemClock.uptimeMillis() < swallowDpadUntilUptime
    }

    // ✅ how many clients are connected to the current room (HOST only)
    private var syncClientCount: Int = 0

    // ✅ keep the fetched servers so we can find host's Plex server by serverId
    private var allServers: List<PlexServer> = emptyList()

    // ------------------- SYNC UI -------------------
    private lateinit var btnStartHost: TextView
    private lateinit var btnListHosts: TextView

    // ------------------- SYNC STATE -------------------
    private val TAG_SYNC = "PlexSyncWS"
    private val wsUrl: String = "wss://sync.example.com"

    // Server error codes (plex_sync_websocket README "Wire contract"). The server closes these
    // sockets itself, so they end the session rather than being retried.
    private val CLIENT_ROOM_END_CODES = setOf("ROOM_CLOSED", "HOST_DISCONNECTED", "ROOM_GONE", "NO_ROOM", "ROOM_FULL", "NOT_JOINED")
    private val SESSION_REFUSED_CODES = setOf("TOO_MANY_ROOMS", "TOO_MANY_CONNECTIONS")

    private enum class SyncMode { NONE, HOST, CLIENT }
    private var syncMode: SyncMode = SyncMode.NONE
    private var syncRoomKey: String? = null
    private var syncConnected = false

    private var prevControllerTimeoutMs: Int? = null
    private var prevControllerHideOnTouch: Boolean? = null

    // "what is playing" minimal identity
    private var currentPlayingRatingKey: String? = null
    private var currentPlayingTitle: String? = null
    private var currentPlayingType: String? = null // "movie" / "episode"

    // CLIENT: in-flight load of the host's media, and the last host state seen
    private var clientSwitchJob: Job? = null
    private var pendingClientRatingKey: String? = null
    private var lastHostState: JSONObject? = null

    // Full Plex metadata of the item playing, for the host's media payload
    private var currentPlayingMeta: PlexPlaybackMeta? = null

    // used by CLIENT to avoid feedback loop when applying sync
    private var applyingRemoteUntilUptime: Long = 0L
    private fun applyingRemoteFor(ms: Long) {
        applyingRemoteUntilUptime = android.os.SystemClock.uptimeMillis() + ms
    }
    private fun isApplyingRemote(): Boolean {
        return android.os.SystemClock.uptimeMillis() < applyingRemoteUntilUptime
    }

    private val MAX_HOST_LEAD_MS = 8_000L
    private val RESUME_LEAD_MS = 3_000L
    private val MIN_CLIENT_BUFFER_MS = 4_000L

    private var catchupJob: Job? = null
    private var pausedForCatchup = false

    private val DRIFT_SEEK_MS = 1200L // hard-seek threshold (web: DRIFT_SEEK_MS)

    private var hostStateJob: Job? = null
    private var nowPlayingOverlayTv: TextView? = null
    private var clientsOverlayTv: TextView? = null

    // ------------------- NEW: MESSAGE ALERT OVERLAY -------------------
    private var msgOverlayTv: TextView? = null
    private var msgHideJob: Job? = null

    private fun ensureMessageOverlay() {
        if (msgOverlayTv != null) return

        val parent = playerContainer as? ViewGroup ?: return

        val tv = TextView(this).apply {
            visibility = View.GONE
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false

            textSize = 14f
            setPadding(18, 12, 18, 12)
            setTextColor(0xFFE7EDF6.toInt())
            // dark translucent bg
            setBackgroundColor(0xCC0B1118.toInt())
        }

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = 24
        }

        parent.addView(tv, lp)
        msgOverlayTv = tv
    }

    private fun showMessageAlert(text: String, fromName: String? = null) {
        ensureMessageOverlay()
        val tv = msgOverlayTv ?: return

        val line = if (!fromName.isNullOrBlank()) "$fromName: $text" else text

        msgHideJob?.cancel()
        tv.text = line
        tv.alpha = 1f
        tv.visibility = View.VISIBLE
        tv.bringToFront()

        // auto-hide + fade
        msgHideJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            delay(2500)
            tv.animate()
                .alpha(0f)
                .setDuration(450)
                .withEndAction {
                    tv.visibility = View.GONE
                    tv.alpha = 1f
                }
                .start()
        }
    }

    private fun sendRoomMessage(text: String) {
        if (text.isBlank()) return
        ensureWsConnected()
        sendJson(JSONObject().apply {
            put("t", "notify")
            put("level", "info")
            put("ttlMs", 6000) // must be a number: the server clamps a string to its 1500ms minimum
            put("text", text)
        })
    }

    private fun sendPing(text: String) {
        sendRoomMessage(text)
    }

    private data class PeerRow(
        val id: String,
        val name: String,
        val role: String,         // "host" or "client"
        val posMs: Long,
        val bufferedMs: Long,
        val playbackState: String,
        val playing: Boolean
    )

    private val roomPeers = LinkedHashMap<String, PeerRow>()

    // WebSocket
    @Volatile private var okWs: WebSocket? = null // read from OkHttp threads in onMessage
    private val okHttp by lazy {
        OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .dispatcher(Dispatcher().apply {
                maxRequests = 8
                maxRequestsPerHost = 4
            })
            .connectionPool(ConnectionPool(2, 2, TimeUnit.MINUTES))
            .build()
    }

    // ------------------- WS CORE (FIXED + OPTIMISED) -------------------
    private var wsConnecting = false

    // Auto-reconnect (webui/js/ws.js): back off 1s -> 30s. A client rejoins its room key; a host
    // gets a new room, since the server closes a host's room with its socket.
    private val RECONNECT_BASE_MS = 1000L
    private val RECONNECT_MAX_MS = 30_000L
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0
    // Between losing the socket and the retry: nothing may open a socket or queue messages, or the
    // server would see traffic before our hello and answer NOT_JOINED.
    private var awaitingReconnect = false

    // Buffered channel to avoid hammering main thread
    private val wsMsgChannel = kotlinx.coroutines.channels.Channel<String>(
        capacity = kotlinx.coroutines.channels.Channel.BUFFERED
    )
    private var wsMsgJob: Job? = null

    // Queue outbound messages until the socket is actually OPEN (fixes “send before open”)
    private val pendingWsSends = ArrayDeque<String>(64)
    private val PENDING_WS_MAX = 64

    private fun startWsConsumerIfNeeded() {
        if (wsMsgJob?.isActive == true) return
        wsMsgJob = lifecycleScope.launch(Dispatchers.Default) {
            for (msg in wsMsgChannel) {
                // Always handle on MAIN because it touches UI/player state
                withContext(Dispatchers.Main.immediate) {
                    handleWsMessage(msg)
                }
            }
        }
    }

    private fun stopWsConsumer() {
        wsMsgJob?.cancel()
        wsMsgJob = null
        // Keep channel instance; it’s fine. We’re just stopping the consumer job.
    }

    private fun enqueueWsMessage(text: String) {
        // If buffer is full, drop this message (better than ANR / memory growth)
        wsMsgChannel.trySend(text)
    }

    private fun flushPendingWsSends() {
        val ws = okWs ?: return
        while (pendingWsSends.isNotEmpty()) {
            val payload = pendingWsSends.removeFirst()
            try {
                ws.send(payload)
            } catch (_: Throwable) {
                // if send fails, push it back once and break
                if (pendingWsSends.size < PENDING_WS_MAX) pendingWsSends.addFirst(payload)
                break
            }
        }
    }

    private fun ensureWsConnected() {
        startWsConsumerIfNeeded()

        if (awaitingReconnect) return
        if (okWs != null) return
        if (wsConnecting) return
        wsConnecting = true

        val req = Request.Builder().url(wsUrl).build()
        okWs = okHttp.newWebSocket(req, object : WebSocketListener() {

            override fun onOpen(webSocket: WebSocket, response: Response) {
                runOnUiThread {
                    // ✅ Ignore callbacks from a socket we already closed or replaced: its late
                    // onClosed used to null out the new socket and tear down the new session.
                    if (webSocket !== okWs) return@runOnUiThread
                    wsConnecting = false
                    syncConnected = true
                    Log.d(TAG_SYNC, "WS open")
                    updateSyncUi()
                    flushPendingWsSends()
                    resetClock()
                    startClockLoop()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                runOnUiThread {
                    if (webSocket !== okWs) return@runOnUiThread
                    Log.e(TAG_SYNC, "WS failure", t)
                    onSocketLost(t.message ?: "connection failed", terminal = false)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                runOnUiThread {
                    if (webSocket !== okWs) return@runOnUiThread
                    Log.d(TAG_SYNC, "WS closed $code $reason")
                    // 4001-4003: the server closed our room or refused the connection; retrying can't help.
                    onSocketLost("closed $code", terminal = code in 4001..4003)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (webSocket !== okWs) return
                // keep this off main; your consumer forwards to main safely
                enqueueWsMessage(text)
            }
        })
    }

    /** The current socket failed or closed. Terminal losses end the session; anything else retries. */
    private fun onSocketLost(reason: String, terminal: Boolean) {
        okWs = null
        wsConnecting = false
        syncConnected = false
        stopClockLoop()
        pendingWsSends.clear() // stale by the time we're back, and must not precede the hello

        val canResume = !terminal &&
                (syncMode == SyncMode.HOST || (syncMode == SyncMode.CLIENT && syncRoomKey != null))
        if (!canResume) {
            // A client whose room is gone has nothing left to follow.
            if (syncMode == SyncMode.CLIENT) stopPlaybackBecauseWsDisconnected(reason)
            disconnectSync()
            status.text = "Sync: Disconnected ($reason)"
            return
        }

        // ✅ Keep playing; retry in the background.
        scheduleReconnect()
        Log.i(TAG_SYNC, "socket lost ($reason); reconnect attempt $reconnectAttempts")
        updateSyncUi()
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        val delayMs = minOf(RECONNECT_MAX_MS, RECONNECT_BASE_MS shl minOf(5, reconnectAttempts))
        reconnectAttempts++
        awaitingReconnect = true
        reconnectJob = lifecycleScope.launch {
            delay(delayMs)
            reconnectNow()
        }
    }

    private fun reconnectNow() {
        awaitingReconnect = false
        pendingWsSends.clear()
        when (syncMode) {
            SyncMode.NONE -> return
            SyncMode.HOST -> {
                syncRoomKey = null
                syncClientCount = 0
                sendJson(JSONObject().apply {
                    put("t", "hello")
                    put("role", "host")
                    put("name", Build.MODEL ?: "AndroidTV")
                })
            }
            SyncMode.CLIENT -> {
                val key = syncRoomKey ?: return
                sendJson(JSONObject().apply {
                    put("t", "hello")
                    put("role", "client")
                    put("key", key)
                    put("name", Build.MODEL ?: "AndroidTV")
                })
            }
        }
        updateSyncUi()
    }

    private fun sendJson(o: JSONObject) {
        val payload = o.toString()

        // Between a lost socket and the retry, drop rather than queue (see awaitingReconnect).
        if (awaitingReconnect) return

        // If not connected/open yet, queue and ensure we connect.
        val ws = okWs
        if (ws == null || !syncConnected) {
            if (pendingWsSends.size >= PENDING_WS_MAX) pendingWsSends.removeFirst()
            pendingWsSends.addLast(payload)
            ensureWsConnected()
            return
        }

        val sent = try { ws.send(payload) } catch (_: Throwable) { false }
        if (!sent) {
            // The socket is closing or broken. Reconnecting also re-sends our hello, which a bare
            // new socket (the old behaviour) never did, leaving it connected but not in the room.
            try { ws.cancel() } catch (_: Throwable) {}
            onSocketLost("send failed", terminal = false)
        }
    }

    // ------------------- HELPERS -------------------
    private fun <T : View> req(id: Int): T =
        findViewById(id) ?: error("Missing view: ${resources.getResourceName(id)}")

    private fun isOverlayVisible(): Boolean = ::pickOverlay.isInitialized && pickOverlay.visibility == View.VISIBLE

    private fun lockControllerVisible() {
        // Save current settings once
        if (prevControllerTimeoutMs == null) {
            prevControllerTimeoutMs = playerView.controllerShowTimeoutMs
            prevControllerHideOnTouch = playerView.controllerHideOnTouch
        }

        // Keep controller visible so it doesn't auto-hide and steal focus
        playerView.controllerShowTimeoutMs = 0          // 0 = never auto-hide
        playerView.controllerHideOnTouch = false
        playerView.showController()
    }

    private fun restoreControllerBehavior() {
        prevControllerTimeoutMs?.let { playerView.controllerShowTimeoutMs = it }
        prevControllerHideOnTouch?.let { playerView.controllerHideOnTouch = it }

        prevControllerTimeoutMs = null
        prevControllerHideOnTouch = null
    }

    /**
     * The episode after this one: next in its season, otherwise the first episode of the next
     * season that has any. Never rolls into specials (season 0). Mirrors webui findNextEpisode.
     * Blocking; call on Dispatchers.IO.
     */
    private fun resolveNextEpisodeRatingKey(server: PlexServer, meta: PlexPlaybackMeta): String? {
        if (meta.type.lowercase() != "episode") return null
        val seasonKey = meta.parentRatingKey ?: return null

        val eps = api.fetchEpisodes(server.baseUrl, server.accessToken, seasonKey)
        val idx = eps.indexOfFirst { it.ratingKey == meta.ratingKey }
        if (idx >= 0 && idx + 1 < eps.size) return eps[idx + 1].ratingKey
        val curIndex = meta.index
        if (idx < 0 && curIndex != null) {
            eps.firstOrNull { (it.episodeIndex ?: -1) > curIndex }?.let { return it.ratingKey }
        }

        val showKey = meta.grandparentRatingKey ?: return null
        val curSeason = meta.parentIndex ?: 0
        val laterSeasons = api.fetchSeasons(server.baseUrl, server.accessToken, showKey)
            .filter { s -> (s.index ?: 0) > 0 && (s.index ?: 0) > curSeason }
            .sortedBy { it.index }
        for (s in laterSeasons) {
            api.fetchEpisodes(server.baseUrl, server.accessToken, s.ratingKey).firstOrNull()?.let { return it.ratingKey }
        }
        return null
    }

    private fun prefetchNextEpisode(server: PlexServer, meta: PlexPlaybackMeta) {
        nextEpisodeJob?.cancel()
        nextEpisodeRatingKey = null
        nextEpisodeForRatingKey = null

        if (meta.type.lowercase() != "episode") return

        nextEpisodeJob = lifecycleScope.launch {
            try {
                val rk = withContext(Dispatchers.IO) { resolveNextEpisodeRatingKey(server, meta) }
                nextEpisodeRatingKey = rk
                nextEpisodeForRatingKey = meta.ratingKey
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                nextEpisodeRatingKey = null
            }
        }
    }

    private var nextInProgress = false

    /** Blocking; call on Dispatchers.IO. */
    private fun findNextEpisodeRatingKey(server: PlexServer, currentEpisodeRatingKey: String): String? {
        val meta = api.fetchPlaybackMeta(server.baseUrl, server.accessToken, currentEpisodeRatingKey)
        return resolveNextEpisodeRatingKey(server, meta)
    }

    private fun playNextEpisodeIfAvailable(server: PlexServer) {
        if (nextInProgress) return
        val cur = currentPlayingRatingKey ?: return
        if (currentPlayingType?.lowercase() != "episode") {
            showMessageAlert("Next is for episodes only")
            return
        }

        nextInProgress = true

        lifecycleScope.launch {
            try {
                // Use the prefetched answer when it belongs to the item playing now.
                val prefetched = nextEpisodeRatingKey.takeIf { nextEpisodeForRatingKey == cur }
                val nextKey = withContext(Dispatchers.IO) {
                    prefetched ?: findNextEpisodeRatingKey(server, cur)
                }

                if (nextKey.isNullOrBlank()) {
                    withContext(Dispatchers.Main.immediate) {
                        // IMPORTANT: do NOT stop/hide the player here
                        showMessageAlert("No next episode found")
                    }
                    return@launch
                }

                val nextMeta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, nextKey)
                }

                withContext(Dispatchers.Main.immediate) {
                    // IMPORTANT: keep the playerContainer visible; don't call stopPlayerOverlay()
                    applyingRemoteFor(1500)
                    resetClientSpeed()

                    player.stop()
                    player.clearMediaItems()

                    // No resume prompt when rolling on to the next episode.
                    startPlayback(server, nextMeta, ratingKeyForSync = nextKey, typeForSync = nextMeta.type, promptResume = false)
                    // BACK should reopen the picker on the episode now playing, not the one first picked.
                    if (!lastShowRatingKey.isNullOrBlank()) {
                        lastPickedEpisodeRatingKey = nextKey
                        lastPickedSeasonRatingKey = nextMeta.parentRatingKey
                    }
                    showMessageAlert("Playing next episode")
                }
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Next episode failed", t)
                withContext(Dispatchers.Main.immediate) {
                    showMessageAlert("Next failed: ${t.message ?: "error"}")
                }
            } finally {
                nextInProgress = false
            }
        }
    }

    private fun startClientStateLoop() {
        clientStateJob?.cancel()
        clientStateJob = lifecycleScope.launch {
            while (isActive) {
                if (syncMode == SyncMode.CLIENT && syncConnected && okWs != null && playerContainer.visibility == View.VISIBLE) {
                    sendJson(JSONObject().apply {
                        put("t", "clientState")
                        put("posMs", player.currentPosition)
                        put("bufferedMs", player.bufferedPosition)
                        put("playing", player.isPlaying)
                        // Same vocabulary as the web viewer; host pacing keys off "buffering".
                        put("playbackState", when (player.playbackState) {
                            Player.STATE_BUFFERING -> "buffering"
                            Player.STATE_ENDED -> "ended"
                            Player.STATE_READY -> if (player.isPlaying) "playing" else "paused"
                            else -> "paused"
                        })
                    })
                }
                delay(1000)
            }
        }
    }

    private fun startTimelineLoop(
        serverBaseUrl: String,
        token: String,
        clientId: String,
        ratingKey: String,
        durationMs: Long?
    ) {
        // Switching items: release the previous item's transcoder on the server.
        val prevKey = timelineRatingKey
        val prevBase = timelineServerBaseUrl
        val prevToken = timelineToken
        if (prevKey != null && prevKey != ratingKey && prevBase != null && prevToken != null) {
            PlexPlayback.stopTranscode(prevBase, prevToken, clientId, prevKey)
        }

        val sessionId = PlexPlayback.sessionIdForRatingKey(ratingKey)

        timelineServerBaseUrl = serverBaseUrl
        timelineToken = token
        timelineClientId = clientId
        timelineSessionId = sessionId
        timelineRatingKey = ratingKey
        timelineDurationMs = durationMs

        startTimelineTicker()
    }

    private fun startTimelineTicker() {
        timelineJob?.cancel()
        timelineJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            while (isActive) {
                if (playerContainer.visibility == View.VISIBLE) {
                    sendTimelineNow()
                    keepTranscodeAliveIfPaused()
                }
                delay(5000)
            }
        }
    }

    /** ✅ onStop cancels the periodic loops; bring back the ones the current state still needs. */
    private fun resumeLoopsForCurrentState() {
        if (!::player.isInitialized) return

        if (playerContainer.visibility == View.VISIBLE && timelineRatingKey != null && timelineJob?.isActive != true) {
            startTimelineTicker()
        }

        if (!syncConnected) return
        if (clockJob?.isActive != true) startClockLoop()
        when (syncMode) {
            SyncMode.HOST -> {
                if (hostStateJob?.isActive != true) startHostStateLoop()
                if (catchupJob?.isActive != true) startCatchupLoopIfNeeded()
            }
            SyncMode.CLIENT -> if (clientStateJob?.isActive != true) startClientStateLoop()
            SyncMode.NONE -> Unit
        }
    }

    private fun sendStoppedTimeline() {
        val base = timelineServerBaseUrl ?: return
        val token = timelineToken ?: return
        val clientId = timelineClientId ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return
        if (!::player.isInitialized) return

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
        if (!::player.isInitialized || player.playWhenReady) return
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTranscodePingAtUptime < TRANSCODE_KEEPALIVE_MS) return
        lastTranscodePingAtUptime = now

        val base = timelineServerBaseUrl ?: return
        val token = timelineToken ?: return
        val clientId = timelineClientId ?: return
        val ratingKey = timelineRatingKey ?: return
        PlexPlayback.pingTranscode(base, token, clientId, ratingKey)
    }

    private fun stopEverythingFromUi() {
        if (playerContainer.visibility == View.VISIBLE) {
            val shouldBroadcastStop = (syncMode == SyncMode.HOST && syncConnected)
            stopPlayerOverlay(sendStop = shouldBroadcastStop)
        }
        if (syncMode == SyncMode.CLIENT) {
            disconnectSync()
        }
    }

    private fun stopTimelineLoop(sendStop: Boolean) {
        timelineJob?.cancel()
        timelineJob = null

        // ✅ The final report runs on a scope that outlives this screen. It used to be queued and
        // then cancelled by the line below, so Plex never saved where playback stopped.
        if (sendStop) sendStoppedTimeline()

        timelineSendJob?.cancel()
        timelineSendJob = null
        lastTimelineSentAtUptime = 0L

        // Release the transcoder; otherwise it runs on the server until Plex times it out.
        val base = timelineServerBaseUrl
        val token = timelineToken
        val clientId = timelineClientId
        val ratingKey = timelineRatingKey
        if (base != null && token != null && clientId != null && ratingKey != null) {
            PlexPlayback.stopTranscode(base, token, clientId, ratingKey)
        }

        timelineServerBaseUrl = null
        timelineToken = null
        timelineClientId = null
        timelineSessionId = null
        timelineRatingKey = null
        timelineDurationMs = null
    }

    private fun sendTimelineNow(stateOverride: String? = null) {
        val base = timelineServerBaseUrl ?: return
        val token = timelineToken ?: return
        val clientId = timelineClientId ?: return
        val sessionId = timelineSessionId ?: return
        val ratingKey = timelineRatingKey ?: return

        if (!::player.isInitialized) return
        if (playerContainer.visibility != View.VISIBLE) return

        // throttle
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastTimelineSentAtUptime < TIMELINE_MIN_INTERVAL_MS) return
        lastTimelineSentAtUptime = now

        // single-flight
        timelineSendJob?.cancel()
        timelineSendJob = lifecycleScope.launch(Dispatchers.Main.immediate) {
            // ✅ Snapshot player state on MAIN thread only
            val playbackState = player.playbackState
            val isPlaying = player.isPlaying
            val timeMs = player.currentPosition.coerceAtLeast(0L)
            val duration = (timelineDurationMs ?: player.duration.takeIf { it > 0L })
            val speed = try { player.playbackParameters.speed } catch (_: Throwable) { 1.0f }

            val state = stateOverride ?: when {
                playbackState == Player.STATE_BUFFERING -> "buffering"
                isPlaying -> "playing"
                else -> "paused"
            }

            // ✅ Do network on IO thread using only captured primitives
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

    private fun stopClientStateLoop() {
        clientStateJob?.cancel()
        clientStateJob = null
    }

    private fun startCatchupLoopIfNeeded() {
        catchupJob?.cancel()
        catchupJob = lifecycleScope.launch {
            while (isActive) {
                if (syncMode == SyncMode.HOST && syncConnected && playerContainer.visibility == View.VISIBLE) {
                    applyHostPacing()
                }
                delay(1000)
            }
        }
    }

    private fun stopCatchupLoop() {
        catchupJob?.cancel()
        catchupJob = null
        pausedForCatchup = false
    }

    private fun openSidebar() {
        if (playerContainer.visibility == View.VISIBLE) return
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
        drawer.openDrawer(GravityCompat.START)
    }

    private fun closeSidebar() {
        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
    }

    private fun setOverlayMode(on: Boolean) {
        val main = findViewById<ViewGroup?>(R.id.mainColumn)
        if (main != null) {
            main.descendantFocusability =
                if (on) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        }

        fun setFocusSafe(v: View?, enable: Boolean) {
            if (v == null) return
            v.isFocusable = enable
            v.isFocusableInTouchMode = enable
        }

        if (::grid.isInitialized) setFocusSafe(grid, !on)
        if (::alphaBar.isInitialized) setFocusSafe(alphaBar, !on)
        if (::serversList.isInitialized) setFocusSafe(serversList, !on)
        if (::sectionsList.isInitialized) setFocusSafe(sectionsList, !on)
        if (::btnStartHost.isInitialized) setFocusSafe(btnStartHost, !on)
        if (::btnListHosts.isInitialized) setFocusSafe(btnListHosts, !on)
    }

    private fun showPickOverlay() {
        // Remember where focus was so closing can give it back (not on a re-render while open).
        if (pickOverlay.visibility != View.VISIBLE) pickReturnFocus = currentFocus
        setOverlayMode(true)

        pickOverlay.visibility = View.VISIBLE
        pickOverlay.bringToFront()

        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
        if (drawer.isDrawerOpen(GravityCompat.START)) drawer.closeDrawer(GravityCompat.START)

        pickOverlay.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_BACK) {
                hidePickOverlay()
                true
            } else false
        }

        pickOverlay.requestFocus()
        pickList.post {
            pickList.requestFocus()
            pickList.scrollToPosition(0)
            pickList.post { focusFirstItem(pickList) }
        }
    }

    private fun hidePickOverlay() {
        pickOverlay.visibility = View.GONE
        pickMode = null
        pickedShow = null
        pickedSeason = null

        setOverlayMode(false)

        // ✅ Derive the drawer lock from sync state (a joined client stays locked) instead of always
        // unlocking, and hand focus back so the remote isn't left pointing at nothing.
        applySyncVisibility()

        val back = pickReturnFocus
        pickReturnFocus = null
        grid.post {
            if (playerContainer.visibility == View.VISIBLE) return@post
            if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) return@post
            if (lastGridFocusedPos != RecyclerView.NO_POSITION) focusGridPosition(lastGridFocusedPos) else grid.requestFocus()
        }
    }

    private fun syncStatusLine(): String {
        val reconnecting = reconnectJob?.isActive == true
        return when (syncMode) {
            SyncMode.NONE -> "Sync: Disconnected"
            SyncMode.HOST -> when {
                syncConnected -> {
                    val key = syncRoomKey ?: "(creating...)"
                    val c = syncClientCount
                    "Sync: HOST • $key • $c client${if (c == 1) "" else "s"}"
                }
                reconnecting -> "Sync: HOST • Reconnecting..."
                else -> "Sync: HOST • Connecting..."
            }
            SyncMode.CLIENT -> when {
                syncConnected -> {
                    val key = syncRoomKey ?: "(joining...)"
                    val hostHasMedia = lastHostState?.let { extractRatingKeyFromState(it) } != null
                    if (hostHasMedia) "Sync: CLIENT • $key" else "Sync: CLIENT • $key • Waiting for host..."
                }
                reconnecting -> "Sync: CLIENT • ${syncRoomKey ?: ""} • Reconnecting..."
                else -> "Sync: CLIENT • Connecting..."
            }
        }
    }

    private fun updateSyncUi() {
        runOnUiThread {
            status.text = syncStatusLine()
            applySyncVisibility()
            updateNowPlayingOverlay()
            updateClientsOverlay()
        }
    }

    // ------------------- SHOW PICKER LAUNCHER -------------------
    private val showPickerLauncher =
        registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()) { result ->
            launchingChildActivity = false
            if (result.resultCode == Activity.RESULT_OK) {

                val srv = selectedServer
                val episodeKey = result.data?.getStringExtra(ShowPickerActivity.RESULT_EPISODE_RATINGKEY)
                val seasonKey  = result.data?.getStringExtra(ShowPickerActivity.RESULT_SEASON_RATINGKEY)

                if (!episodeKey.isNullOrBlank() && srv != null) {
                    returnToEpisodePickerOnExit = true
                    lastPickedSeasonRatingKey = seasonKey
                    lastPickedEpisodeRatingKey = episodeKey
                    playRatingKey(srv, episodeKey)
                }
            }
        }

    // ------------------- LIFECYCLE -------------------
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_plex_library)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        drawer = req(R.id.drawer)

        pickOverlay = req(R.id.pickOverlay)
        pickTitle = req(R.id.pickTitle)
        pickSubtitle = req(R.id.pickSubtitle)
        pickList = req(R.id.pickList)

        pickAdapter = PickListAdapter(emptyList())
        pickList.layoutManager = LinearLayoutManager(this)
        pickList.adapter = pickAdapter
        pickOverlay.visibility = View.GONE

        status = req(R.id.status)
        serversList = req(R.id.serversList)
        sectionsList = req(R.id.sectionsList)
        grid = req(R.id.grid)
        playerView = req(R.id.playerView)
        nowPlayingOverlayTv = playerView.findViewById(R.id.exo_now_playing)
        clientsOverlayTv = playerView.findViewById(R.id.exo_clients)
        playerContainer = req(R.id.playerContainer)

        btnStartHost = req(R.id.btnStartHost)
        btnListHosts = req(R.id.btnListHosts)

        alphaBar = req(R.id.alphaBar)
        setupAlphaBar()

        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)

        drawer.addDrawerListener(object : DrawerLayout.DrawerListener {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {}
            override fun onDrawerStateChanged(newState: Int) {}

            override fun onDrawerClosed(drawerView: View) {
                swallowDpadFor(180)
                grid.post {
                    grid.stopScroll()
                    if (!libraryChangedOnThisClose && lastGridFocusedPos != RecyclerView.NO_POSITION) {
                        focusGridPosition(lastGridFocusedPos)
                    } else {
                        grid.requestFocus()
                    }
                    libraryChangedOnThisClose = false
                }
            }

            override fun onDrawerOpened(drawerView: View) {
                val selectedPos = sectionsAdapter.getSelectedIndex()
                if (selectedPos >= 0 && selectedPos < sectionsAdapter.itemCount) {
                    focusRowAt(sectionsList, selectedPos)
                    return
                }
                if (sectionsAdapter.itemCount > 0) {
                    focusFirstItem(sectionsList)
                } else if (serversAdapter.itemCount > 0) {
                    focusFirstItem(serversList)
                } else {
                    btnStartHost.requestFocus()
                }
            }
        })

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isOverlayVisible()) {
                    hidePickOverlay()
                    return
                }

                if (playerContainer.visibility == View.VISIBLE) {
                    handlePlayerBack()
                    return
                }

                if (drawer.isDrawerOpen(GravityCompat.START)) {
                    closeSidebar()
                    return
                }
                openSidebar()
            }
        })

        plexToken = getSharedPreferences("plex", MODE_PRIVATE).getString("plexToken", "") ?: ""
        if (plexToken.isBlank()) {
            status.text = "Missing Plex token"
            finish()
            return
        }

        api = PlexApi(plexToken, PlexClientId.get(this))
        repo = PlexRepository(api)

        setupSidebar()
        setupGrid()
        setupPlayer()

        // ✅ FIX: actually start the WS consumer (and keep it running)
        startWsConsumerIfNeeded()

        setupSyncButtons()

        updateSyncUi()
        loadServersAndInitialLibrary()
    }

    override fun onStart() {
        super.onStart()
        // ✅ FIX: after background/foreground, ensure consumer exists (you were cancelling it in onStop)
        startWsConsumerIfNeeded()

        if (::player.isInitialized && playerView.player == null) {
            playerView.player = player
        }

        resumeLoopsForCurrentState()
    }

    private fun updateNowPlayingOverlay() {
        val tv = nowPlayingOverlayTv ?: return

        if (playerContainer.visibility != View.VISIBLE) {
            tv.visibility = View.GONE
            tv.text = ""
            return
        }

        tv.visibility = View.VISIBLE
        tv.text = buildNowPlayingLine()
    }

    private fun fmtMs(ms: Long): String {
        var s = (ms / 1000L).coerceAtLeast(0L)
        val h = s / 3600
        s %= 3600
        val m = s / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun buildNowPlayingLine(): String {
        val type = currentPlayingType?.lowercase()

        if (type == "episode") {
            val series = currentSeriesTitle ?: "(Unknown series)"
            val s = currentSeasonIndex
            val e = currentEpisodeIndex
            val se = if (s != null && e != null) "S%02dE%02d".format(s, e)
            else if (s != null) "S%02d".format(s)
            else null

            val epTitle = currentEpisodeTitle ?: currentPlayingTitle ?: "(Unknown episode)"

            return if (se != null) "Now Playing: $series • $se • $epTitle"
            else "Now Playing: $series • $epTitle"
        }

        val title = currentPlayingTitle ?: "(Unknown)"
        return "Now Playing: $title"
    }

    private fun applyMetaToNowPlaying(meta: PlexPlaybackMeta, typeOverride: String?) {
        val t = (typeOverride ?: meta.type).lowercase()

        currentPlayingMeta = meta
        currentPlayingTitle = meta.title
        currentPlayingType = t

        if (t == "episode") {
            currentSeriesTitle = meta.grandparentTitle
            currentSeasonIndex = meta.parentIndex
            currentEpisodeIndex = meta.index
            currentEpisodeTitle = meta.title
        } else {
            currentSeriesTitle = null
            currentSeasonIndex = null
            currentEpisodeIndex = null
            currentEpisodeTitle = null
        }

        updateNowPlayingOverlay()
    }

    private fun updateClientsOverlay() {
        val tv = clientsOverlayTv ?: return

        val show = (playerContainer.visibility == View.VISIBLE)
        if (!show) {
            tv.visibility = View.GONE
            tv.text = ""
            return
        }

        if (syncMode == SyncMode.NONE || !syncConnected) {
            tv.visibility = View.VISIBLE
            tv.text = "Room: (not synced)"
            return
        }

        val list = roomPeers.values.toList()
        val lines = buildString {
            append("Room:\n")
            for (p in list) {
                append("• ")
                append(if (p.role == "host") "HOST " else "CLIENT ")
                append(p.name)
                append("  ")
                append(fmtMs(p.posMs))
                append(if (p.playing) " ▶" else " ❚❚")
                append("\n")
            }
        }.trimEnd()

        tv.visibility = View.VISIBLE
        tv.text = lines
    }

    override fun onStop() {
        super.onStop()

        // ✅ Cancel anything that could start playback after backgrounding.
        // (Not pagingJob: cancelling its collector froze the grid's paging after returning.)
        hostStateJob?.cancel(); hostStateJob = null
        clientStateJob?.cancel(); clientStateJob = null
        catchupJob?.cancel(); catchupJob = null
        timelineJob?.cancel(); timelineJob = null
        msgHideJob?.cancel(); msgHideJob = null
        timelineSendJob?.cancel(); timelineSendJob = null

        // ✅ Leave sync while backgrounded (but not when opening our own show picker). Done
        // explicitly: callbacks from a closed socket are ignored, so they no longer do it for us.
        if (!launchingChildActivity && !isChangingConfigurations) {
            if (syncMode != SyncMode.NONE) {
                stopPlaybackBecauseWsDisconnected("background")
                disconnectSync()
            } else {
                try { okWs?.close(1000, "background") } catch (_: Throwable) {}
                okWs = null
                wsConnecting = false
                syncConnected = false
            }
        }

        // ✅ Keep the player alive. Just pause + detach from the view.
        if (::player.isInitialized) {
            try {
                player.pause()
                // optional: reduce work while backgrounded
                player.playWhenReady = false
                // Detach view to avoid surface issues on TV backgrounding
                playerView.player = null
            } catch (_: Throwable) {}
        }
    }

    override fun onDestroy() {
        msgHideJob?.cancel(); msgHideJob = null
        timelineSendJob?.cancel(); timelineSendJob = null

        hostStateJob?.cancel(); hostStateJob = null
        clientStateJob?.cancel(); clientStateJob = null
        catchupJob?.cancel(); catchupJob = null
        timelineJob?.cancel(); timelineJob = null

        disconnectSync()
        // Report "stopped" if we're being destroyed mid-playback, so the resume point is saved.
        stopTimelineLoop(sendStop = ::playerContainer.isInitialized && playerContainer.visibility == View.VISIBLE)

        if (::player.isInitialized) {
            try {
                playerView.player = null
                player.stop()
                player.clearMediaItems()
                player.release()
            } catch (_: Throwable) {}
        }

        // extra OkHttp cleanup (helps on low-memory devices)
        try {
            okHttp.dispatcher.executorService.shutdown()
            okHttp.connectionPool.evictAll()
        } catch (_: Throwable) {}

        super.onDestroy()
    }

    private fun clientForceDisconnect(reason: String) {
        Log.d(TAG_SYNC, "clientForceDisconnect: $reason")

        if (playerContainer.visibility == View.VISIBLE) {
            applyingRemoteFor(1200)
            stopPlayerOverlay(sendStop = false)
        }

        stopPlaybackBecauseWsDisconnected(reason)
        disconnectSync()
        // After disconnectSync(), which resets the status line.
        status.text = "Sync: Disconnected ($reason)"
    }

    // ------------------- SYNC BUTTONS -------------------
    private fun setupSyncButtons() {


        btnStartHost.setOnClickListener {
            // In any sync state (including connecting or reconnecting) this button is DISCONNECT.
            if (syncMode != SyncMode.NONE) {
                disconnectSync()
                return@setOnClickListener
            }

            ensureWsConnected()
            syncMode = SyncMode.HOST
            syncRoomKey = null
            syncClientCount = 0
            updateSyncUi()

            sendJson(JSONObject().apply {
                put("t", "hello")
                put("role", "host")
                put("name", Build.MODEL ?: "AndroidTV")
            })
        }

        btnListHosts.setOnClickListener {
            if (syncMode == SyncMode.HOST) return@setOnClickListener
            ensureWsConnected()
            sendJson(JSONObject().apply { put("t", "listHosts") })
            status.text = "Sync: Fetching hosts..."
        }

        btnStartHost.setOnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) { v.performClick(); true } else false
        }
        btnListHosts.setOnKeyListener { v, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) { v.performClick(); true } else false
        }
    }

    private fun disconnectSync() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { disconnectSync() }
            return
        }

        Log.d(TAG_SYNC, "disconnectSync()")

        hostStateJob?.cancel(); hostStateJob = null
        clientStateJob?.cancel(); clientStateJob = null
        catchupJob?.cancel(); catchupJob = null
        timelineJob?.cancel(); timelineJob = null
        timelineSendJob?.cancel(); timelineSendJob = null

        lastSyncStateV = -1
        pendingWsSends.clear()

        clientSwitchJob?.cancel(); clientSwitchJob = null
        pendingClientRatingKey = null
        lastHostState = null
        stopClockLoop()
        resetClock()
        lastClientBackAtUptime = 0L
        // The closed socket's callbacks are ignored, so nothing else would clear this.
        wsConnecting = false
        reconnectJob?.cancel(); reconnectJob = null
        reconnectAttempts = 0
        awaitingReconnect = false

        try { okWs?.close(1000, "disconnect") } catch (_: Throwable) {}
        okWs = null

        syncConnected = false
        syncMode = SyncMode.NONE
        syncRoomKey = null
        syncClientCount = 0

        stopClientStateLoop()
        stopCatchupLoop()
        resetClientSpeed()
        updateSyncUi()
    }

    // ------------------- WS HANDLING -------------------
    private fun handleWsMessage(text: String) {
        try {
            val msg = JSONObject(text)
            when (msg.optString("t")) {
                "welcome" -> {
                    val role = msg.str("role")
                    val key = msg.optString("key")
                    syncSelfId = msg.optString("id").takeIf { it.isNotBlank() }
                    // The server's first welcome (role null) only carries our peer id.
                    if (role == null) return
                    lastSyncStateV = -1

                    val wasReconnect = reconnectAttempts > 0
                    reconnectAttempts = 0

                    if (role == "host") {
                        syncMode = SyncMode.HOST
                        syncRoomKey = key.takeIf { it.isNotBlank() }
                        updateSyncUi()

                        // A fresh room: the first state must go out even if nothing changed locally.
                        lastHostSentRatingKey = null
                        lastHostSentPlaying = null
                        lastHostSentPosBucket = -1L

                        startHostStateLoop()
                        startCatchupLoopIfNeeded()
                        if (playerContainer.visibility == View.VISIBLE) sendHostStateNow()
                        // The server can't hand a host its old room back, so this is a new key.
                        if (wasReconnect) showMessageAlert("Reconnected • new room ${syncRoomKey ?: ""}")
                        return
                    }

                    if (role == "client") {
                        syncMode = SyncMode.CLIENT
                        syncRoomKey = key.takeIf { it.isNotBlank() }
                        updateSyncUi()
                        startClientStateLoop()
                        if (wasReconnect) showMessageAlert("Reconnected to room ${syncRoomKey ?: ""}")
                        return
                    }
                }

                "pong" -> {
                    if (msg.has("ts") && msg.has("serverTime")) {
                        addClockSample(msg.optLong("ts"), msg.optLong("serverTime"))
                    }
                    return
                }

                "notify" -> {
                    val textBody = msg.optString("text").ifBlank {
                        msg.optString("message").ifBlank { "(message)" }
                    }

                    val fromObj = msg.optJSONObject("from") ?: msg.optJSONObject("by")
                    val fromName = fromObj?.optString("name")?.takeIf { it.isNotBlank() }

                    showMessageAlert(textBody, fromName)
                    return
                }

                "peer" -> {
                    val event = msg.optString("event")
                    val peerObj = msg.optJSONObject("peer")
                    val role = peerObj?.optString("role") ?: ""

                    if (syncMode == SyncMode.HOST && role == "client") {
                        when (event) {
                            "join" -> syncClientCount++
                            "leave" -> syncClientCount = (syncClientCount - 1).coerceAtLeast(0)
                        }
                        updateSyncUi()
                        return
                    }

                    if (syncMode == SyncMode.CLIENT && role == "host" && event == "leave") {
                        clientForceDisconnect("host disconnected")
                        return
                    }
                }

                "hosts" -> {
                    if (syncMode == SyncMode.HOST) return

                    val arr = msg.optJSONArray("hosts") ?: JSONArray()
                    val hosts = ArrayList<HostRow>()
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        // key is null when the server hides room keys; such a room can't be joined.
                        val key = o.str("key") ?: continue
                        val hostName = o.str("hostName") ?: "Host"
                        val clientCount = o.optInt("clientCount", 0)

                        val source = o.optJSONObject("source")
                        val serverName = source?.str("serverName")

                        val media = o.optJSONObject("media")
                        val mediaTitle = media?.str("title")
                        val mediaType = media?.str("type")

                        val playing = o.optBoolean("playing", false)

                        hosts.add(
                            HostRow(
                                key = key,
                                hostName = hostName,
                                clientCount = clientCount,
                                serverName = serverName,
                                mediaTitle = mediaTitle,
                                mediaType = mediaType,
                                playing = playing
                            )
                        )
                    }

                    if (drawer.isDrawerOpen(GravityCompat.START)) {
                        drawer.closeDrawer(GravityCompat.START)
                        drawer.postDelayed({
                            showHostsOverlay(hosts)
                            swallowDpadFor(250)
                        }, 220)
                    } else {
                        showHostsOverlay(hosts)
                        swallowDpadFor(250)
                    }
                }

                "sync" -> {
                    if (syncMode != SyncMode.CLIENT) return

                    if (msg.has("stateV")) {
                        lastSyncStateV = msg.optInt("stateV", lastSyncStateV)
                    }

                    val state = msg.optJSONObject("state") ?: return
                    lastHostState = state
                    // posMs is correct as of hostClock (server wall clock).
                    lastSyncHostClock = msg.optLong("hostClock", msg.optLong("serverTime", 0L))
                    applyRemoteSync(state)
                }

                "state" -> {
                    // ✅ Web host may broadcast "state" directly.
                    if (syncMode != SyncMode.CLIENT) return
                    lastHostState = msg
                    lastSyncHostClock = 0L
                    applyRemoteSync(msg)
                    return
                }

                "control" -> {
                    val by = msg.optJSONObject("by")
                    val byId = by?.optString("id")?.takeIf { it.isNotBlank() }
                    if (byId != null && byId == syncSelfId) return

                    val action = msg.optString("action")
                    val posMs = if (msg.has("posMs")) msg.optLong("posMs") else -1L

                    if (syncMode == SyncMode.HOST) {
                        when (action) {
                            "pause" -> if (player.isPlaying) player.pause()
                            "play" -> if (!player.isPlaying) player.play()
                            "seek" -> if (posMs >= 0) player.seekTo(posMs)
                            "stop" -> stopPlayerOverlay(sendStop = false)
                        }
                        if (playerContainer.visibility == View.VISIBLE) sendHostStateNow()
                    }

                    if (syncMode == SyncMode.CLIENT) {
                        when (action) {
                            "pause" -> {
                                applyingRemoteFor(600)
                                if (player.isPlaying) player.pause()
                            }
                            "play" -> {
                                applyingRemoteFor(600)
                                if (!player.isPlaying) player.play()
                            }
                            "seek" -> if (posMs >= 0) {
                                applyingRemoteFor(1200)
                                resetClientSpeed()
                                player.seekTo(posMs)
                            }
                            "stop" -> {
                                applyingRemoteFor(1200)
                                if (playerContainer.visibility == View.VISIBLE) stopPlayerOverlay(sendStop = false)
                            }
                        }
                    }
                }

                "clients" -> {
                    if (syncMode == SyncMode.NONE) return

                    val arr = msg.optJSONArray("peers") ?: JSONArray()
                    roomPeers.clear()

                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        if (id.isBlank()) continue

                        roomPeers[id] = PeerRow(
                            id = id,
                            name = o.optString("name", if (o.optString("role") == "host") "Host" else "Client"),
                            role = o.optString("role", "client"),
                            posMs = o.optLong("posMs", 0L).coerceAtLeast(0L),
                            bufferedMs = o.optLong("bufferedMs", 0L).coerceAtLeast(0L),
                            playbackState = o.optString("playbackState", "unknown"),
                            playing = o.optBoolean("playing", false)
                        )
                    }

                    updateClientsOverlay()
                }

                "error" -> {
                    val code = msg.optString("code")
                    val message = msg.optString("message")
                    status.text = "Sync error: $code • $message"

                    if (code == "STALE_CONTROL") return

                    if (syncMode == SyncMode.CLIENT && code in CLIENT_ROOM_END_CODES) {
                        clientForceDisconnect(code)
                        return
                    }

                    if (code in SESSION_REFUSED_CODES) {
                        disconnectSync()
                        status.text = "Sync error: $code • $message"
                        return
                    }
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG_SYNC, "Bad WS message: $text", t)
        }
    }

    // ------------------- CLIENT: HOST LIST OVERLAY -------------------
    private data class HostRow(
        val key: String,
        val hostName: String,
        val clientCount: Int,
        val serverName: String?,
        val mediaTitle: String?,
        val mediaType: String?,
        val playing: Boolean
    )

    private fun showHostsOverlay(hosts: List<HostRow>) {
        pickMode = "hosts"
        pickTitle.text = "Hosts"
        pickSubtitle.text = if (hosts.isEmpty()) "No active hosts" else "Select a host to join"

        if (hosts.isEmpty()) {
            pickAdapter.submit(
                listOf(PickRow("No hosts online", "Start one on another device", onPick = { }))
            )
            showPickOverlay()
            return
        }

        pickAdapter.submit(
            hosts.map { h ->
                val title = "${h.hostName} • ${h.key}"
                val sub = buildString {
                    if (!h.serverName.isNullOrBlank()) append("${h.serverName} • ")
                    append("${h.clientCount} clients")
                    if (!h.mediaTitle.isNullOrBlank()) {
                        append(" • ${h.mediaType ?: "media"} • ${h.mediaTitle}")
                    }
                    append(if (h.playing) " • Playing" else " • Paused")
                }

                PickRow(
                    title = title,
                    sub = sub,
                    onPick = {
                        ensureWsConnected()
                        syncMode = SyncMode.CLIENT
                        syncRoomKey = h.key
                        updateSyncUi()

                        sendJson(JSONObject().apply {
                            put("t", "hello")
                            put("role", "client")
                            put("key", h.key)
                            put("name", Build.MODEL ?: "AndroidTV")
                        })

                        hidePickOverlay()
                    }
                )
            }
        )

        showPickOverlay()
    }

    // ------------------- SYNC APPLY (CLIENT) -------------------
    private fun findServerById(serverId: String?): PlexServer? {
        if (serverId.isNullOrBlank()) return null
        return allServers.firstOrNull { it.clientIdentifier == serverId }
    }

    private fun extractRatingKeyFromState(state: JSONObject): String? {
        // Shapes seen on the wire:
        // 1) media.plex.ratingKey  (older Android hosts)
        // 2) media.ratingKey       (web host, current Android host)
        // 3) state.ratingKey       (some senders)
        // 4) media.id as a bare number (web) or "plex:<ratingKey>" (older Android hosts)
        val media = state.optJSONObject("media")
        media?.optJSONObject("plex")?.str("ratingKey")?.let { return it }
        media?.str("ratingKey")?.let { return it }
        state.str("ratingKey")?.let { return it }

        val id = media?.str("id")?.removePrefix("plex:")?.trim() ?: return null
        return id.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun extractTypeFromState(state: JSONObject): String? =
        state.optJSONObject("media")?.str("type") ?: state.str("type")

    /**
     * ✅ Load the host's media, or switch to it when the host changed item (e.g. next episode).
     * Single-flight per ratingKey: repeated syncs for the item already loading are ignored,
     * and a newer ratingKey cancels an older load.
     */
    private fun startClientMediaFromSync(state: JSONObject, ratingKey: String) {
        if (syncMode != SyncMode.CLIENT) return
        if (ratingKey == pendingClientRatingKey && clientSwitchJob?.isActive == true) return

        val hostServerId = state.optJSONObject("source")?.str("serverId")
        // ✅ No fallback when the host named a server: the same ratingKey on another server is a different item.
        val server = if (hostServerId != null) {
            findServerById(hostServerId)
        } else {
            selectedServer ?: allServers.firstOrNull()
        }
        if (server == null) {
            status.text = if (hostServerId != null) {
                "Sync: You don't have access to the host's Plex server"
            } else {
                "Sync: Can't find Plex server for host"
            }
            return
        }

        val switching = playerContainer.visibility == View.VISIBLE
        Log.i(TAG_SYNC, "media ${if (switching) "switch" else "start"} ${currentPlayingRatingKey ?: "(none)"} -> $ratingKey")

        clientSwitchJob?.cancel()
        pendingClientRatingKey = ratingKey

        // Stop the old item talking over the load; guarded so it is not echoed as a local pause.
        applyingRemoteFor(2500)
        if (switching) {
            resetClientSpeed()
            player.pause()
        }

        clientSwitchJob = lifecycleScope.launch {
            try {
                status.text = if (switching) "Sync: Host changed media, loading..." else "Sync: Starting host media..."

                val meta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, ratingKey)
                }
                if (syncMode != SyncMode.CLIENT || pendingClientRatingKey != ratingKey) return@launch

                // Act on the freshest host state: the metadata fetch can take a while.
                val latest = lastHostState?.takeIf { extractRatingKeyFromState(it) == ratingKey } ?: state

                applyingRemoteFor(2500)
                startPlaybackFromSync(
                    server = server,
                    meta = meta,
                    ratingKeyForSync = ratingKey,
                    typeForSync = extractTypeFromState(latest) ?: meta.type,
                    startPosMs = projectedHostPos(
                        latest.optLong("posMs", 0L).coerceAtLeast(0L),
                        latest.optBoolean("playing", false)
                    ),
                    startPlaying = latest.optBoolean("playing", false)
                )
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Sync start failed", t)
                status.text = "Sync start failed: ${t.message ?: "(no message)"}"
            } finally {
                if (pendingClientRatingKey == ratingKey) pendingClientRatingKey = null
            }
        }
    }

    private fun applySyncVisibility() {
        val isClientConnected = (syncMode == SyncMode.CLIENT && syncConnected)
        val isHosting = (syncMode == SyncMode.HOST)

        if (isClientConnected) {
            serversList.visibility = View.GONE
            sectionsList.visibility = View.GONE
            alphaBar.visibility = View.GONE

            drawer.closeDrawer(GravityCompat.START)
            drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
        } else {
            serversList.visibility = View.VISIBLE
            sectionsList.visibility = View.VISIBLE
            alphaBar.visibility = View.VISIBLE
            drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
        }

        val showDisconnectOnly = syncMode != SyncMode.NONE

        btnStartHost.visibility = View.VISIBLE
        btnStartHost.text = if (showDisconnectOnly) "DISCONNECT" else "START SYNC HOSTING"

        btnListHosts.visibility = if (showDisconnectOnly || isHosting) View.GONE else View.VISIBLE
        btnListHosts.isEnabled = btnListHosts.visibility == View.VISIBLE

        if (isClientConnected) {
            btnStartHost.requestFocus()
        }
    }

    private fun startPlaybackFromSync(
        server: PlexServer,
        meta: PlexPlaybackMeta,
        ratingKeyForSync: String?,
        typeForSync: String?,
        startPosMs: Long,
        startPlaying: Boolean
    ) {
        if (isFinishing || isDestroyed) return
        if (!::player.isInitialized) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { startPlaybackFromSync(server, meta, ratingKeyForSync, typeForSync, startPosMs, startPlaying) }
            return
        }

        val clientId = PlexClientId.get(this)

        val (uri, mode) = PlexPlayback.chooseBestUri(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            meta = meta,
            clientId = clientId
        )

        startTimelineLoop(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            clientId = clientId,
            ratingKey = meta.ratingKey,
            durationMs = meta.durationMs
        )

        currentPlayingRatingKey = ratingKeyForSync
        currentPlayingTitle = meta.title
        currentPlayingType = typeForSync

        // A synced item never returns to a locally-opened episode picker.
        returnToEpisodePickerOnExit = false
        lastClientPlaying = null
        resetClientSpeed()
        ignoreDriftUntilUptime = android.os.SystemClock.uptimeMillis() + IGNORE_DRIFT_AFTER_LOAD_MS

        // Start position goes with the item, so no separate seek (and no seek discontinuity to echo).
        player.setMediaItem(MediaItem.fromUri(uri), startPosMs)
        player.prepare()
        player.playWhenReady = startPlaying

        playerContainer.visibility = View.VISIBLE
        playerContainer.bringToFront()

        grid.clearFocus()
        grid.isEnabled = false
        grid.isFocusable = false
        grid.isFocusableInTouchMode = false

        alphaBar.clearFocus()
        alphaBar.isEnabled = false
        alphaBar.isFocusable = false
        alphaBar.isFocusableInTouchMode = false

        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)

        playerView.post {
            playerView.requestFocus()
            playerView.showController()
            focusPlayerControlsNow()
        }

        status.text = "Sync: Playing • ${meta.title} • $mode"
        updateNowPlayingOverlay()
        applyMetaToNowPlaying(meta, typeForSync)
        updateClientsOverlay()
    }

    private fun applyRemoteSync(state: JSONObject) {
        val rk = extractRatingKeyFromState(state)

        if (rk.isNullOrBlank()) {
            clientSwitchJob?.cancel()
            pendingClientRatingKey = null
            if (playerContainer.visibility == View.VISIBLE) {
                applyingRemoteFor(1200)
                stopPlayerOverlay(sendStop = false)
                currentPlayingRatingKey = null
                currentPlayingTitle = null
                currentPlayingType = null
            }
            if (playerContainer.visibility != View.VISIBLE) status.text = syncStatusLine()
            return
        }

        // ✅ Host changed item (next episode, new pick): load it instead of seeking the old one.
        if (playerContainer.visibility != View.VISIBLE || rk != currentPlayingRatingKey) {
            startClientMediaFromSync(state, rk)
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
            resetClientSpeed()
            return
        }

        // The position is meaningless while the stream is (re)loading; correcting now would
        // just stack seeks on top of the rebuffer.
        if (player.playbackState != Player.STATE_READY) {
            resetClientSpeed()
            return
        }

        val now = android.os.SystemClock.uptimeMillis()
        if (now < ignoreDriftUntilUptime) {
            resetClientSpeed()
            return
        }

        // Aim at where the host is now, not where it was when the server stamped this sync.
        val target = projectedHostPos(posMs, playing)
        val driftMs = target - player.currentPosition
        val absDrift = abs(driftMs)

        // Only a large gap justifies a seek, and seeks are rate-limited (webui applyDrift).
        if (absDrift >= DRIFT_SEEK_MS && now - lastHardSeekAtUptime > SEEK_COOLDOWN_MS) {
            lastHardSeekAtUptime = now
            ignoreDriftUntilUptime = now + IGNORE_DRIFT_AFTER_SEEK_MS
            resetClientSpeed()
            applyingRemoteFor(600)
            player.seekTo(target)
            return
        }

        // Small drift: a slight rate change, ramping to full strength at the seek threshold.
        if (playing && absDrift >= DRIFT_NUDGE_MS) {
            val mag = (absDrift.toFloat() / DRIFT_SEEK_MS).coerceIn(0f, 1f) * NUDGE_MAX
            setClientSpeed(if (driftMs > 0) 1f + mag else 1f - mag)
            return
        }

        resetClientSpeed()
    }

    // ------------------- HOST STATE SEND -------------------
    private fun startHostStateLoop() {
        hostStateJob?.cancel()
        hostStateJob = lifecycleScope.launch {
            while (isActive) {
                if (syncMode == SyncMode.HOST && okWs != null && syncConnected && playerContainer.visibility == View.VISIBLE) {
                    sendHostStateNow()
                }
                delay(1000)
            }
        }
    }

    private var lastHostSentPosBucket: Long = -1L
    private var lastHostSentPlaying: Boolean? = null
    private var lastHostSentRatingKey: String? = null

    private fun sendHostStateNow() {
        val rk = currentPlayingRatingKey
        val playing = player.isPlaying
        val posBucket = player.currentPosition / 1000L // 1s buckets

        if (rk == lastHostSentRatingKey && playing == lastHostSentPlaying && posBucket == lastHostSentPosBucket) {
            return
        }

        lastHostSentRatingKey = rk
        lastHostSentPlaying = playing
        lastHostSentPosBucket = posBucket

        val srv = selectedServer ?: return

        val source = JSONObject().apply {
            put("serverId", srv.clientIdentifier)
            put("serverName", srv.name)
        }

        // ✅ Same shape as the web host (webui/js/ws.js buildHostMediaPayload). A bare numeric id lets
        // web viewers resolve the item directly; "plex:<rk>" sent them into a title search.
        val meta = currentPlayingMeta?.takeIf { it.ratingKey == rk }
        val media: Any = if (rk.isNullOrBlank()) JSONObject.NULL else JSONObject().apply {
            put("id", rk)
            put("ratingKey", rk)
            put("key", rk)
            put("type", currentPlayingType ?: meta?.type ?: JSONObject.NULL)
            put("title", currentPlayingTitle ?: JSONObject.NULL)
            put("grandparentTitle", meta?.grandparentTitle ?: JSONObject.NULL)
            put("parentTitle", meta?.parentTitle ?: JSONObject.NULL)
            put("parentIndex", meta?.parentIndex ?: JSONObject.NULL)
            put("index", meta?.index ?: JSONObject.NULL)
            put("year", meta?.year ?: JSONObject.NULL)
            put("guid", meta?.guid ?: JSONObject.NULL)
            put("durationMs", meta?.durationMs ?: JSONObject.NULL)
            // Kept for older Android clients, which look here first.
            put("plex", JSONObject().apply { put("ratingKey", rk) })
        }

        val msg = JSONObject().apply {
            put("t", "state")
            put("source", source)
            put("media", media)
            put("playing", player.isPlaying)
            put("posMs", player.currentPosition)
            put("rate", 1.0)
            val dur = player.duration
            if (dur > 0) put("durMs", dur)
        }

        sendJson(msg)
    }

    // ------------------- UI + PLEX -------------------
    private fun setupAlphaBar() {
        val letters = buildList {
            add("#")
            for (c in 'A'..'Z') add(c.toString())
        }

        alphaAdapter = AlphaAdapter(letters) { letter ->
            val srv = selectedServer
            val sec = selectedSection
            if (srv == null || sec == null) {
                status.text = "Pick server + library first"
                return@AlphaAdapter
            }

            lifecycleScope.launch {
                try {
                    val startIndex = withContext(Dispatchers.IO) {
                        api.findStartForLetter(
                            serverBaseUrl = srv.baseUrl,
                            serverToken = srv.accessToken,
                            sectionKey = sec.key,
                            letter = letter,
                            pageSize = 120
                        )
                    }
                    grid.post { focusGridPosition(startIndex) }
                } catch (t: Throwable) {
                    Log.e("PlexLibrary", "A-Z jump failed", t)
                }
            }
        }

        alphaBar.layoutManager = LinearLayoutManager(this)
        alphaBar.adapter = alphaAdapter
    }

    private fun focusRowAt(rv: RecyclerView, pos: Int) {
        rv.post {
            rv.scrollToPosition(pos)
            rv.post {
                rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                    ?: focusFirstItem(rv)
            }
        }
    }

    private fun setupSidebar() {
        serversAdapter = SidebarAdapter(
            items = emptyList(),
            toText = { it.name },
            onClick = { server ->
                selectedServer = server
                mediaAdapter.setThumbContext(server.baseUrl, server.accessToken)
                status.text = "Server: ${server.name} (loading libraries...)"
                loadSections(server, keepSidebarOpen = true)
            }
        )

        sectionsAdapter = SidebarAdapter(
            items = emptyList(),
            toText = { "${it.title} (${it.type})" },
            onClick = { section ->
                selectedSection = section
                val srv = selectedServer
                if (srv != null) {
                    status.text = "Library: ${section.title} (loading...)"
                    closeSidebar()
                    loadSectionPaged(srv, section)
                } else {
                    status.text = "No server selected"
                }
            }
        )

        serversList.layoutManager = LinearLayoutManager(this)
        serversList.adapter = serversAdapter

        sectionsList.layoutManager = LinearLayoutManager(this)
        sectionsList.adapter = sectionsAdapter
    }

    private fun focusFirstItem(rv: RecyclerView) {
        rv.post {
            val vh0 = rv.findViewHolderForAdapterPosition(0)
            if (vh0 != null) {
                vh0.itemView.requestFocus()
            } else {
                rv.scrollToPosition(0)
                rv.post { rv.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
            }
        }
    }

    private fun setupGrid() {
        val spanCount = (resources.displayMetrics.widthPixels / resources.displayMetrics.density / 220f)
            .toInt()
            .coerceIn(2, 6)

        grid.layoutManager = GridLayoutManager(this, spanCount)

        mediaAdapter = MediaPagingAdapter { item, pos -> onMediaClicked(item, pos) }
        grid.adapter = mediaAdapter

        grid.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                view.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) {
                        val pos = grid.getChildAdapterPosition(v)
                        if (pos != RecyclerView.NO_POSITION) lastGridFocusedPos = pos
                    }
                }
            }
            override fun onChildViewDetachedFromWindow(view: View) {}
        })

        grid.post { grid.requestFocus() }
        grid.addItemDecoration(SpacesItemDecoration(16))

        lifecycleScope.launch {
            mediaAdapter.loadStateFlow
                .distinctUntilChangedBy { it.refresh }
                .collectLatest { state ->
                    when (val r = state.refresh) {
                        is LoadState.Loading -> status.text = "Loading items..."
                        is LoadState.Error -> status.text =
                            "Load error: ${r.error::class.java.simpleName}: ${r.error.message ?: "(no message)"}"
                        is LoadState.NotLoading -> {
                            val sec = selectedSection?.title ?: "Library"
                            status.text = "$sec • Ready"
                        }
                    }
                }
        }
    }

    private fun openKeyboardOverlay(onSend: (String) -> Unit) {
        lockControllerVisible()

        val overlay = findViewById<FrameLayout>(R.id.keyboard_overlay)
        val input = findViewById<BackAwareEditText>(R.id.keyboard_text)
        val sendBtn = findViewById<Button>(R.id.keyboard_send)

        fun close() {
            restoreControllerBehavior()

            overlay.visibility = View.GONE

            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(input.windowToken, 0)

            input.setText("")

            playerView.isFocusable = true
            playerView.isFocusableInTouchMode = true
            playerView.requestFocus()
        }

        fun sendNow() {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) onSend(text)
            close()
        }

        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        overlay.elevation = 1000f

        playerView.isFocusable = false
        playerView.isFocusableInTouchMode = false

        input.onImeBack = { close() }
        overlay.setOnClickListener { close() }

        sendBtn.setOnClickListener { sendNow() }

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendNow()
                true
            } else false
        }

        overlay.isFocusableInTouchMode = true
        overlay.requestFocus()
        overlay.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                close()
                true
            } else false
        }

        input.requestFocus()
        input.post {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun setupPlayer() {
        val clientId = PlexClientId.get(this)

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

        val mediaSourceFactory = DefaultMediaSourceFactory(httpFactory)

// allocator: controls how much memory ExoPlayer can allocate for buffering.
// setTrimOnReset(true) helps it release memory more aggressively between items.
        val allocator = DefaultAllocator(true, 64 * 1024      )

// LoadControl caps:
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

        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .build()

        playerView.player = player


        // ✅ NEW: Wire PING button
        playerView.post {

            val subBtn = findViewById<View>(R.id.exo_sub)

            fun updateSubIcon() {
                val p = player ?: return
                val disabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
                subBtn.alpha = if (disabled) 0.45f else 1f
            }

            subBtn.setOnClickListener {
                val cur = player.trackSelectionParameters

                // Toggle by flipping TRACK_TYPE_TEXT disabled state
                val isDisabled = cur.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)

                player.trackSelectionParameters = cur.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !isDisabled)
                    .build()

                updateSubIcon()
            }

            val nextBtn = playerView.findViewById<View?>(R.id.exo_nextep)
            nextBtn?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true

                setOnClickListener {
                    if (syncMode == SyncMode.CLIENT) {
                        showMessageAlert("Host controls playback")
                        return@setOnClickListener
                    }
                    val srv = selectedServer ?: return@setOnClickListener
                    playNextEpisodeIfAvailable(srv)
                }

                setOnKeyListener { v, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                    ) {
                        v.performClick()
                        true
                    } else false
                }
            }

            val stopBtn = playerView.findViewById<View?>(R.id.exo_stop)
            stopBtn?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true

                setOnClickListener { stopEverythingFromUi() }

                setOnKeyListener { v, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                    ) {
                        v.performClick()
                        true
                    } else false
                }
            }

            val pingBtn = playerView.findViewById<View?>(R.id.exo_ping)
            pingBtn?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true

                setOnClickListener {
                    openKeyboardOverlay { keyboardMessage ->
                        sendPing(keyboardMessage)
                    }
                }

                setOnKeyListener { v, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                    ) {
                        v.performClick()
                        true
                    } else false
                }
            }

            val sleepBtn = playerView.findViewById<View?>(R.id.exo_sleep)
            sleepBtn?.apply {
                isFocusable = true
                isFocusableInTouchMode = true
                isClickable = true

                setOnClickListener {
                    sendPing("i am feeling sleepy")
                }

                setOnKeyListener { v, keyCode, event ->
                    if (event.action == KeyEvent.ACTION_DOWN &&
                        (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
                    ) {
                        v.performClick()
                        true
                    } else false
                }
            }
        }

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (playerContainer.visibility == View.VISIBLE) {
                    sendTimelineNow()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // ✅ Intent, not isPlaying: buffering flips isPlaying, which used to broadcast a
                // pause to the whole room every time this client rebuffered.
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    handleLocalPlayWhenReadyChanged(playWhenReady)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playerContainer.visibility == View.VISIBLE) {
                    sendTimelineNow()
                }
                // Clients follow the host to the next item; they never advance on their own.
                if (playbackState == Player.STATE_ENDED && syncMode != SyncMode.CLIENT) {
                    val srv = selectedServer
                    if (srv != null && currentPlayingType?.lowercase() == "episode") {
                        playNextEpisodeIfAvailable(srv)
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (syncMode != SyncMode.CLIENT) return
                if (isApplyingRemote()) return
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    sendClientControl("seek", player.currentPosition)
                    if (playerContainer.visibility == View.VISIBLE) {
                        sendTimelineNow()
                    }
                }
            }
        })

        playerView.post {
            listOf(
                androidx.media3.ui.R.id.exo_play_pause,
                androidx.media3.ui.R.id.exo_progress
            ).forEach { id ->
                playerView.findViewById<View?>(id)?.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                }
            }
        }

        playerView.post {
            (playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress) as? DefaultTimeBar)
                ?.setKeyTimeIncrement(SEEK_STEP_MS)
        }

        playerView.controllerShowTimeoutMs = 5000
        playerView.controllerAutoShow = false
        playerView.useController = true

        playerView.post {
            playerView.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)
                ?.setAnimationEnabled(false)
        }

        ensureMessageOverlay()
    }

    private fun handleLocalPlayWhenReadyChanged(playWhenReady: Boolean) {
        // Track every change, including remotely-applied ones, so the next local press compares
        // against what the player is actually doing.
        val prev = lastClientPlaying
        lastClientPlaying = playWhenReady

        if (syncMode != SyncMode.CLIENT) return
        if (playerContainer.visibility != View.VISIBLE) return
        if (isApplyingRemote()) return
        if (isSuppressClientPlaying()) return
        if (prev == playWhenReady) return

        suppressClientPlayingFor(500)
        sendClientControl(if (playWhenReady) "play" else "pause", null)
    }

    private fun showControlsAndFocus() {
        playerView.showController()
        playerView.post {
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
                ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress)?.requestFocus()
        }
    }

    private fun isDescendant(child: View?, parent: View?): Boolean {
        if (child == null || parent == null) return false
        var v: View? = child
        while (v != null) {
            if (v === parent) return true
            v = (v.parent as? View)
        }
        return false
    }

    private fun focusPlayerControlsNow() {
        val playPause =
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)
                ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play)
                ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_pause)

        if (playPause != null) {
            playPause.isFocusable = true
            playPause.isFocusableInTouchMode = true
            playPause.requestFocus()
            return
        }

        val timebar = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress)
        if (timebar != null) {
            timebar.isFocusable = true
            timebar.isFocusableInTouchMode = true
            timebar.requestFocus()
            return
        }

        playerView.requestFocus()
    }

    private fun ensureControllerKeepsFocus() {
        val controller = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller)
        if (controller != null && !isDescendant(currentFocus, controller)) {
            focusPlayerControlsNow()
        }
    }

    private fun loadServersAndInitialLibrary() {
        status.text = "Loading Plex servers..."
        lifecycleScope.launch {
            try {
                val servers = withContext(Dispatchers.IO) { api.fetchServers() }
                if (servers.isEmpty()) {
                    status.text = "No Plex servers found"
                    return@launch
                }

                allServers = servers

                serversAdapter.submit(servers)
                focusFirstItem(serversList)

                selectedServer = servers.first()
                sectionsAdapter.setSelected { it.key == selectedSection?.key }

                status.text = "Server: ${selectedServer!!.name} (loading libraries...)"
                loadSections(selectedServer!!, true)
                openSidebar()
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Failed loading servers", t)
                status.text = "Failed loading servers: ${t.message ?: "(no message)"}"
            }
        }
    }

    private fun loadSections(server: PlexServer, keepSidebarOpen: Boolean) {
        lifecycleScope.launch {
            try {
                status.text = "Loading libraries for ${server.name}..."

                // ✅ Race every connection at once instead of waiting out each dead one in turn.
                val (updatedServer, sections) = withContext(Dispatchers.IO) {
                    api.fetchSectionsWithFallback(server)
                }

                if (sections.isEmpty()) {
                    status.text = "No libraries on server ${server.name}"
                    return@launch
                }

                selectedServer = updatedServer
                // Keep the working URL for sync lookups by server id as well.
                allServers = allServers.map { if (it.clientIdentifier == updatedServer.clientIdentifier) updatedServer else it }
                mediaAdapter.setThumbContext(updatedServer.baseUrl, updatedServer.accessToken)

                sectionsAdapter.submit(sections)
                serversAdapter.setSelected { it.clientIdentifier == updatedServer.clientIdentifier }

                selectedSection = null
                sectionsAdapter.clearSelection()

                status.text = "Select a library..."

                if (keepSidebarOpen) {
                    openSidebar()
                    focusFirstItem(sectionsList)
                } else {
                    focusFirstItem(sectionsList)
                }
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Failed loading sections", t)
                status.text = "Failed loading libraries: ${t.message ?: "(no message)"}"
            }
        }
    }

    private fun resetGridToTop() {
        lastGridFocusedPos = 0
        val lm = grid.layoutManager as? GridLayoutManager
        lm?.scrollToPositionWithOffset(0, 0) ?: grid.scrollToPosition(0)
        grid.post {
            val vh = grid.findViewHolderForAdapterPosition(0)
            if (vh != null) vh.itemView.requestFocus() else grid.requestFocus()
        }
    }

    private fun loadSectionPaged(server: PlexServer, section: PlexSection) {
        pagingJob?.cancel()
        mediaAdapter.setThumbContext(server.baseUrl, server.accessToken)
        resetGridToTop()

        pagingJob = lifecycleScope.launch {
            repo.pagedSection(
                serverBaseUrl = server.baseUrl,
                serverToken = server.accessToken,
                sectionKey = section.key
            ).collectLatest { pagingData ->
                mediaAdapter.submitData(pagingData)
            }
        }
    }

    private fun playWithResumePrompt(
        uri: android.net.Uri,
        resumeToMs: Long,
        startNow: (startPosMs: Long) -> Unit
    ) {
        // If no valid resume point, just start from beginning
        if (resumeToMs <= 0L) {
            startNow(0L)
            return
        }

        fun fmt(ms: Long): String {
            val s = ms / 1000
            val h = s / 3600
            val m = (s % 3600) / 60
            val sec = s % 60
            return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
        }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Resume playback?")
            .setMessage("Continue from ${fmt(resumeToMs)}")
            .setCancelable(false)
            .setPositiveButton("Resume") { d, _ ->
                d.dismiss()
                startNow(resumeToMs)
            }
            .setNegativeButton("Start Over") { d, _ ->
                d.dismiss()
                startNow(0L)
            }
            .show()
    }

    private fun startPlayback(
        server: PlexServer,
        meta: PlexPlaybackMeta,
        ratingKeyForSync: String?,
        typeForSync: String?,
        promptResume: Boolean = true
    ) {
        if (isFinishing || isDestroyed) return
        if (!::player.isInitialized) return
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { startPlayback(server, meta, ratingKeyForSync, typeForSync, promptResume) }
            return
        }
        val clientId = PlexClientId.get(this)

        val (uri, _) = PlexPlayback.chooseBestUri(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            meta = meta,
            clientId = clientId
        )

        currentPlayingRatingKey = ratingKeyForSync
        currentPlayingTitle = meta.title
        currentPlayingType = typeForSync

        prefetchNextEpisode(server, meta)

        startTimelineLoop(
            serverBaseUrl = server.baseUrl,
            token = server.accessToken,
            clientId = clientId,
            ratingKey = meta.ratingKey,
            durationMs = meta.durationMs
        )

        playerView.useController = true
        playerView.controllerAutoShow = false
        playerView.controllerShowTimeoutMs = 5000

        // ✅ Ask first, then load once at the chosen position. Loading before the prompt started a
        // second transcode and played from 0 behind the dialog (and a host broadcast that to the room).
        val resumeMs = meta.viewOffsetMs ?: 0L
        val resumeTo = if (promptResume && resumeMs >= 15_000L) resumeMs else 0L

        playWithResumePrompt(uri, resumeTo) { startPosMs ->
            if (isFinishing || isDestroyed) return@playWithResumePrompt
            player.setMediaItem(MediaItem.fromUri(uri), startPosMs)
            player.prepare()
            player.playWhenReady = true
            if (syncMode == SyncMode.HOST) sendHostStateNow()
        }

        playerContainer.visibility = View.VISIBLE
        playerContainer.bringToFront()

        grid.clearFocus()
        grid.isEnabled = false
        grid.isFocusable = false
        grid.isFocusableInTouchMode = false

        alphaBar.clearFocus()
        alphaBar.isEnabled = false
        alphaBar.isFocusable = false
        alphaBar.isFocusableInTouchMode = false

        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)

        playerContainer.setOnClickListener { focusPlayerControlsNow() }
        playerContainer.setOnTouchListener { _, _ -> true }

        playerView.post {
            playerView.requestFocus()
            playerView.showController()
            focusPlayerControlsNow()
        }

        if (syncMode == SyncMode.HOST) {
            startHostStateLoop()
            sendHostStateNow()
        }

        updateClientsOverlay()
        applyMetaToNowPlaying(meta, typeForSync)
        updateNowPlayingOverlay()
    }

    private fun playRatingKey(server: PlexServer, ratingKey: String) {
        lifecycleScope.launch {
            try {
                val meta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, ratingKey)
                }
                startPlayback(server, meta, ratingKeyForSync = ratingKey, typeForSync = meta.type)
            } catch (t: Throwable) {
                Log.e("PlexLibrary", "Play failed", t)
                status.text = "Play failed: ${t.message ?: "(no message)"}"
            }
        }
    }

    private fun stopPlaybackBecauseWsDisconnected(reason: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { stopPlaybackBecauseWsDisconnected(reason) }
            return
        }

        if (playerContainer.visibility != View.VISIBLE) {
            status.text = "Sync: Disconnected ($reason)"
            return
        }

        applyingRemoteFor(1200)
        resetClientSpeed()

        stopPlayerOverlay(sendStop = false)
        status.text = "Sync: Disconnected ($reason)"
    }

    private fun reopenEpisodePicker() {
        // Never launch the picker from the background (e.g. playback stopped because Home left the room).
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val srv = selectedServer ?: return
        val showKey = lastShowRatingKey ?: return
        val showTitle = lastShowTitle ?: ""

        val i = Intent(this, ShowPickerActivity::class.java).apply {
            putExtra(ShowPickerActivity.EXTRA_SERVER_BASEURL, srv.baseUrl)
            putExtra(ShowPickerActivity.EXTRA_SERVER_TOKEN, srv.accessToken)
            putExtra(ShowPickerActivity.EXTRA_SHOW_RATINGKEY, showKey)
            putExtra(ShowPickerActivity.EXTRA_SHOW_TITLE, showTitle)

            putExtra(ShowPickerActivity.EXTRA_RESTORE_SEASON_RATINGKEY, lastPickedSeasonRatingKey)
            putExtra(ShowPickerActivity.EXTRA_RESTORE_EPISODE_RATINGKEY, lastPickedEpisodeRatingKey)
        }
        launchingChildActivity = true
        showPickerLauncher.launch(i)
    }

    private fun onMediaClicked(item: PlexMediaItem, clickedPos: Int) {
        val srv = selectedServer ?: run {
            status.text = "Pick a server first"
            return
        }

        lastPlayedGridPos = clickedPos

        when (item.type) {
            "show" -> {
                lastShowRatingKey = item.ratingKey
                lastShowTitle = item.title
                lastPickedEpisodeRatingKey = null
                returnToShowPicker = false
                returnToEpisodePickerOnExit = false

                val i = Intent(this, ShowPickerActivity::class.java).apply {
                    putExtra(ShowPickerActivity.EXTRA_SERVER_BASEURL, srv.baseUrl)
                    putExtra(ShowPickerActivity.EXTRA_SERVER_TOKEN, srv.accessToken)
                    putExtra(ShowPickerActivity.EXTRA_SHOW_RATINGKEY, item.ratingKey)
                    putExtra(ShowPickerActivity.EXTRA_SHOW_TITLE, item.title)
                }
                launchingChildActivity = true
                showPickerLauncher.launch(i)
            }
            else -> {
                currentPlayingType = item.type
                playRatingKey(srv, item.ratingKey)
            }
        }
    }

    private fun applyHostPacing() {
        if (!player.isPlaying && !pausedForCatchup) return
        if (roomPeers.isEmpty()) return

        val hostPos = player.currentPosition

        val clients = roomPeers.values.filter { it.role == "client" }
        if (clients.isEmpty()) {
            if (pausedForCatchup && !player.isPlaying) {
                pausedForCatchup = false
                player.play()
            }
            return
        }

        var worstLead = Long.MIN_VALUE
        var worst: PeerRow? = null

        for (c in clients) {
            val lead = hostPos - c.posMs
            if (lead > worstLead) {
                worstLead = lead
                worst = c
            }
        }

        val w = worst ?: return

        val clientBufferAhead = (w.bufferedMs - w.posMs).coerceAtLeast(0L)
        val clientStruggling =
            (w.playbackState == "buffering") || (clientBufferAhead < MIN_CLIENT_BUFFER_MS)

        if (!pausedForCatchup && player.isPlaying && worstLead > MAX_HOST_LEAD_MS && clientStruggling) {
            pausedForCatchup = true
            player.pause()
            Log.i(TAG_SYNC, "PACING: pausing host (lead=${worstLead}ms, client=${w.name}, bufAhead=${clientBufferAhead}ms, state=${w.playbackState})")
            return
        }

        if (pausedForCatchup && !player.isPlaying) {
            val anyBuffering = clients.any { it.playbackState == "buffering" }
            if (!anyBuffering && worstLead < RESUME_LEAD_MS) {
                pausedForCatchup = false
                player.play()
                Log.i(TAG_SYNC, "PACING: resuming host (lead=${worstLead}ms)")
            }
        }
    }

    private fun stopPlayerOverlay(sendStop: Boolean) {
        resetClientSpeed()
        stopTimelineLoop(sendStop = sendStop)

        if (sendStop && syncMode == SyncMode.HOST && syncConnected) {
            sendJson(JSONObject().apply {
                put("t", "control")
                put("action", "stop")
            })
            // ✅ Also report "nothing playing", as the web host does; otherwise the server keeps
            // dead-reckoning the old item for the room.
            sendJson(JSONObject().apply {
                put("t", "state")
                val srv = selectedServer
                put("source", if (srv == null) JSONObject.NULL else JSONObject().apply {
                    put("serverId", srv.clientIdentifier)
                    put("serverName", srv.name)
                })
                put("media", JSONObject.NULL)
                put("playing", false)
                put("posMs", 0)
                put("rate", 1.0)
                put("durMs", JSONObject.NULL)
            })
            lastHostSentRatingKey = null
            lastHostSentPlaying = null
            lastHostSentPosBucket = -1L
        }

        player.stop()
        player.clearMediaItems()
        playerContainer.visibility = View.GONE

        pausedForCatchup = false
        grid.isEnabled = true
        grid.isFocusable = true
        grid.isFocusableInTouchMode = true

        alphaBar.isEnabled = true
        alphaBar.isFocusable = true
        alphaBar.isFocusableInTouchMode = true

        currentPlayingRatingKey = null
        currentPlayingMeta = null
        currentPlayingTitle = null
        currentPlayingType = null
        currentSeriesTitle = null
        currentSeasonIndex = null
        currentEpisodeIndex = null
        currentEpisodeTitle = null
        updateNowPlayingOverlay()

        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)

        if (returnToEpisodePickerOnExit && !lastShowRatingKey.isNullOrBlank()) {
            returnToEpisodePickerOnExit = false
            reopenEpisodePicker()
            return
        }

        if (lastPlayedGridPos != RecyclerView.NO_POSITION) {
            focusGridPosition(lastPlayedGridPos)
        } else if (lastGridFocusedPos != RecyclerView.NO_POSITION) {
            focusGridPosition(lastGridFocusedPos)
        } else {
            grid.requestFocus()
        }

        roomPeers.clear()
        updateNowPlayingOverlay()
        updateClientsOverlay()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (isOverlayVisible()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_BACK) {
                hidePickOverlay()
                return true
            }
            return super.dispatchKeyEvent(event)
        }

        if (shouldSwallowDpad(event)) return true

        if (playerContainer.visibility != View.VISIBLE) {
            return super.dispatchKeyEvent(event)
        }

        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN

        if (keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
            if (isDown) stopEverythingFromUi()
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (isDown) handlePlayerBack()
            return true
        }

        // ✅ Media keys act on the first press. The player applies them and a client's change is sent
        // once, from onPlayWhenReadyChanged (it used to be sent up to three times from here). Only
        // D-pad keys are spent on revealing hidden controls.
        if (isDown && isMediaKey(keyCode) && !isControllerVisible()) {
            playerView.showController()
        }
        if (isDown && isDpadKey(keyCode) && !isControllerVisible()) {
            showControlsAndFocus()
            return true
        }

        val handled = super.dispatchKeyEvent(event)

        if (isDown && isDpadKey(keyCode)) {
            playerView.post { ensureControllerKeepsFocus() }
        }

        return handled
    }

    private var lastClientBackAtUptime = 0L
    private val LEAVE_ROOM_BACK_WINDOW_MS = 2000L

    /** BACK in the player: hide the controls, else stop. A client presses BACK twice to leave the room. */
    private fun handlePlayerBack() {
        if (isControllerVisible()) {
            hideControllerNow()
            playerView.requestFocus()
            return
        }

        if (syncMode == SyncMode.CLIENT) {
            // ✅ Stopping alone bounced straight back: the host's next sync restarts playback.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastClientBackAtUptime > LEAVE_ROOM_BACK_WINDOW_MS) {
                lastClientBackAtUptime = now
                showMessageAlert("Press BACK again to leave the room")
                return
            }
            lastClientBackAtUptime = 0L
            stopEverythingFromUi()
            return
        }

        stopPlayerOverlay(sendStop = true)
    }

    private fun sendClientControl(action: String, posMs: Long?) {
        if (syncMode != SyncMode.CLIENT) return
        ensureWsConnected()

        val o = JSONObject().apply {
            put("t", "control")
            put("action", action)
            if (posMs != null) put("posMs", posMs)
            if (lastSyncStateV >= 0) put("baseV", lastSyncStateV)
        }

        sendJson(o)
    }

    private fun isDpadKey(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP ||
                keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
                keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
                keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
                keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                keyCode == KeyEvent.KEYCODE_ENTER
    }

    private fun isMediaKey(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
                keyCode == KeyEvent.KEYCODE_MEDIA_STOP
    }

    private fun focusGridPosition(pos: Int) {
        lastGridFocusedPos = pos

        val lm = grid.layoutManager as? GridLayoutManager ?: run {
            grid.scrollToPosition(pos)
            return
        }

        lm.scrollToPositionWithOffset(pos, 0)

        fun tryFocus(attempt: Int) {
            val vh = grid.findViewHolderForAdapterPosition(pos)
            if (vh != null) {
                vh.itemView.requestFocus()
                return
            }
            if (attempt < 10) {
                grid.postOnAnimation { tryFocus(attempt + 1) }
            } else {
                grid.requestFocus()
            }
        }

        grid.postOnAnimation { tryFocus(0) }
    }

    private fun isControllerVisible(): Boolean {
        val controller = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller)
        return controller?.visibility == View.VISIBLE
    }

    private fun hideControllerNow() {
        try {
            playerView.hideController()
        } catch (_: Throwable) {
            val controller = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller)
            controller?.visibility = View.GONE
        }
    }
}

/** org.json's optString turns JSON null into the string "null"; treat null, missing and blank as absent. */
private fun JSONObject.str(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
