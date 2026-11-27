package com.kruxsys.klex.sync

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * The sync server connection: one OkHttp WebSocket, a send queue that survives until the socket is
 * open, auto-reconnect with backoff, and the ping/pong clock.
 *
 * Every socket event (open, message, failure, close) goes through one queue and is handled on the
 * main thread in arrival order, and events from a socket that has since been closed or replaced
 * are dropped.
 */
class SyncSocket(
    /** The server address, read at each connect (Settings may change it); "" = none set, nothing connects. */
    private val url: () -> String,
    private val scope: CoroutineScope,
    private val listener: Listener,
    /**
     * The first frame of every connection, sent before anything queued: Krex's `auth` with the Plex
     * token (read at each open, so a Home-user switch is picked up). null sends nothing.
     */
    private val opening: () -> JSONObject? = { null }
) {
    interface Listener {
        /** The socket opened; anything queued has been sent. */
        fun onSocketOpen()

        /** A server message (pongs are consumed here for the clock). */
        fun onSocketMessage(msg: JSONObject)

        /** Whether a lost socket should be retried, e.g. because we are still in a room. */
        fun shouldReconnect(terminal: Boolean): Boolean

        /** The socket was lost; [retrying] says whether a reconnect is scheduled. */
        fun onSocketLost(reason: String, retrying: Boolean)

        /** The retry delay elapsed: re-send hello (sending opens a new socket). */
        fun onReconnectDue()
    }

    private sealed class Event(val socket: WebSocket) {
        class Open(socket: WebSocket) : Event(socket)
        class Message(socket: WebSocket, val text: String) : Event(socket)
        class Failure(socket: WebSocket, val error: Throwable, val reason: String) : Event(socket)
        class Closed(socket: WebSocket, val code: Int, val reason: String) : Event(socket)
    }

    private val clientDelegate = lazy {
        OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .dispatcher(Dispatcher().apply {
                maxRequests = 8
                maxRequestsPerHost = 4
            })
            .connectionPool(ConnectionPool(2, 2, TimeUnit.MINUTES))
            .build()
    }
    private val client by clientDelegate

    @Volatile private var ws: WebSocket? = null
    private var connecting = false

    var isOpen = false
        private set

    // Queue outbound messages until the socket is actually OPEN (fixes "send before open").
    private val pending = ArrayDeque<String>(PENDING_MAX)
    private val events = Channel<Event>(Channel.UNLIMITED)

    val clock = ServerClock()
    private var clockJob: Job? = null

    // Auto-reconnect (webui/js/ws.js): back off 1s -> 30s.
    private var reconnectJob: Job? = null
    private var reconnectAttempts = 0

    // Between losing the socket and the retry: nothing may open a socket or queue messages, or the
    // server would see traffic before our hello and answer NOT_JOINED.
    private var awaitingReconnect = false

    val isReconnecting: Boolean get() = reconnectJob?.isActive == true

    init {
        scope.launch(Dispatchers.Main.immediate) {
            for (event in events) dispatch(event)
        }
    }

    fun connect() {
        if (awaitingReconnect) return
        if (ws != null || connecting) return
        val address = url()
        if (address.isBlank()) {
            Log.w(SyncProtocol.TAG, "no sync server set; not connecting")
            return
        }
        connecting = true
        Log.i(SyncProtocol.TAG, "WS connecting to $address")

        val request = Request.Builder().url(address).build()
        ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                events.trySend(Event.Open(webSocket))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                events.trySend(Event.Message(webSocket, text))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // ✅ Keep the handshake's HTTP status: "can't reach" alone made on-device diagnosis guesswork.
                val code = response?.code
                try { response?.close() } catch (_: Throwable) {}
                events.trySend(Event.Failure(webSocket, t, SyncErrors.describeFailure(t, code, address)))
            }

            // ✅ Answer the server's close frame. OkHttp only calls onClosed once we have sent ours,
            // so without this a server close (4001–4003: room over) never reached the terminal
            // check, and the socket just sat half-closed until a ping failed and we reconnected.
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try { webSocket.close(code, null) } catch (_: Throwable) { webSocket.cancel() }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(Event.Closed(webSocket, code, reason))
            }
        })
    }

    /** Send now if open; otherwise queue it and connect. Dropped while waiting to reconnect. */
    fun send(message: JSONObject) {
        if (awaitingReconnect) return
        val payload = message.toString()

        val socket = ws
        if (socket == null || !isOpen) {
            if (pending.size >= PENDING_MAX) pending.removeFirst()
            pending.addLast(payload)
            connect()
            return
        }

        val sent = try { socket.send(payload) } catch (_: Throwable) { false }
        if (!sent) {
            // The socket is closing or broken. Reconnecting also re-sends our hello, which a bare
            // new socket never did, leaving it connected but not in the room.
            try { socket.cancel() } catch (_: Throwable) {}
            lost("send failed", terminal = false)
        }
    }

    /** Close on purpose: no reconnect, nothing left queued. */
    fun close(reason: String = "disconnect") {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
        awaitingReconnect = false
        pending.clear()
        stopClockLoop()
        clock.reset()

        val socket = ws
        ws = null
        connecting = false
        isOpen = false
        try { socket?.close(1000, reason) } catch (_: Throwable) {}
    }

    /** Whether the join being confirmed came from a reconnect; resets the backoff either way. */
    fun consumeReconnect(): Boolean {
        val was = reconnectAttempts > 0
        reconnectAttempts = 0
        return was
    }

    /** After onStop: restart the ping loop if the socket is still open. */
    fun ensureClockLoop() {
        if (isOpen && clockJob?.isActive != true) startClockLoop()
    }

    fun release() {
        close("destroy")
        if (clientDelegate.isInitialized()) {
            // Extra OkHttp cleanup (helps on low-memory devices).
            try {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            } catch (_: Throwable) {}
        }
    }

    private fun dispatch(event: Event) {
        // ✅ Ignore events from a socket we already closed or replaced: its late onClosed used to
        // null out the new socket and tear down the new session.
        if (event.socket !== ws) return

        when (event) {
            is Event.Open -> {
                connecting = false
                isOpen = true
                Log.i(SyncProtocol.TAG, "WS open")
                // ✅ auth goes first: the server answers listHosts/hello only for a verified connection
                // (and holds them until the check is done, so they can follow at once).
                opening()?.let { first -> try { event.socket.send(first.toString()) } catch (_: Throwable) {} }
                flushPending()
                clock.reset()
                startClockLoop()
                listener.onSocketOpen()
            }

            is Event.Message -> {
                try {
                    val msg = JSONObject(event.text)
                    if (msg.optString("t") == "pong") {
                        if (msg.has("ts") && msg.has("serverTime")) {
                            clock.addSample(msg.optLong("ts"), msg.optLong("serverTime"))
                        }
                        return
                    }
                    listener.onSocketMessage(msg)
                } catch (t: Throwable) {
                    Log.e(SyncProtocol.TAG, "Bad WS message: ${event.text}", t)
                }
            }

            is Event.Failure -> {
                Log.e(SyncProtocol.TAG, "WS failure: ${event.reason}", event.error)
                lost(event.reason, terminal = false)
            }

            is Event.Closed -> {
                Log.d(SyncProtocol.TAG, "WS closed ${event.code} ${event.reason}")
                lost(SyncErrors.describeClose(event.code, event.reason), terminal = SyncProtocol.isTerminalCloseCode(event.code))
            }
        }
    }

    private fun lost(reason: String, terminal: Boolean) {
        ws = null
        connecting = false
        isOpen = false
        stopClockLoop()
        pending.clear() // stale by the time we're back, and must not precede the hello

        val retrying = listener.shouldReconnect(terminal)
        if (retrying) scheduleReconnect()
        Log.i(SyncProtocol.TAG, "socket lost ($reason); retrying=$retrying attempt=$reconnectAttempts")
        listener.onSocketLost(reason, retrying)
    }

    private fun scheduleReconnect() {
        if (reconnectJob?.isActive == true) return
        val delayMs = minOf(RECONNECT_MAX_MS, RECONNECT_BASE_MS shl minOf(5, reconnectAttempts))
        reconnectAttempts++
        awaitingReconnect = true
        reconnectJob = scope.launch {
            delay(delayMs)
            awaitingReconnect = false
            pending.clear()
            listener.onReconnectDue()
        }
    }

    private fun flushPending() {
        val socket = ws ?: return
        while (pending.isNotEmpty()) {
            val payload = pending.removeFirst()
            val sent = try { socket.send(payload) } catch (_: Throwable) { false }
            if (!sent) {
                // Push it back once and stop; the close that follows handles the rest.
                if (pending.size < PENDING_MAX) pending.addFirst(payload)
                break
            }
        }
    }

    private fun startClockLoop() {
        clockJob?.cancel()
        clockJob = scope.launch {
            // A few quick samples first so the first sync is already compensated.
            repeat(3) {
                sendClockPing()
                delay(400)
            }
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
        val socket = ws ?: return
        if (!isOpen) return
        try { socket.send(SyncProtocol.ping(System.currentTimeMillis()).toString()) } catch (_: Throwable) {}
    }

    private companion object {
        const val PENDING_MAX = 64
        const val RECONNECT_BASE_MS = 1000L
        const val RECONNECT_MAX_MS = 30_000L
        const val CLOCK_PING_MS = 5000L
    }
}
