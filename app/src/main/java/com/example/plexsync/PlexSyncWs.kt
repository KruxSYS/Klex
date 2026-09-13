package com.example.plexsync

import android.util.Log
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class PlexSyncWs(
    private val wsUrl: String,
    private val name: String
) {
    data class HostInfo(
        val key: String,
        val hostName: String,
        val clientCount: Int,
        val serverName: String?,
        val mediaTitle: String?,
        val mediaType: String?,
        val playing: Boolean,
        val posMs: Long
    )

    data class ChatMsg(
        val text: String,
        val fromName: String? = null,
        val fromId: String? = null
    )

    private val client = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    private var ws: WebSocket? = null

    var onHostKey: ((String) -> Unit)? = null
    var onHosts: ((List<HostInfo>) -> Unit)? = null
    var onError: ((String) -> Unit)? = null

    // ✅ NEW
    var onMessage: ((ChatMsg) -> Unit)? = null

    fun connect(onConnected: (() -> Unit)? = null) {
        if (ws != null) return

        val req = Request.Builder().url(wsUrl).build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                onConnected?.invoke()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    when (msg.optString("t")) {
                        "welcome" -> {
                            val role = msg.optString("role")
                            val key = msg.optString("key")
                            if (role == "host" && key.isNotBlank()) {
                                onHostKey?.invoke(key)
                            }
                        }

                        "hosts" -> {
                            val arr = msg.optJSONArray("hosts") ?: JSONArray()
                            val list = ArrayList<HostInfo>(arr.length())
                            for (i in 0 until arr.length()) {
                                val o = arr.getJSONObject(i)
                                val media = o.optJSONObject("media")
                                val source = o.optJSONObject("source")
                                val serverName = source?.optString("serverName")?.takeIf { it.isNotBlank() }

                                list.add(
                                    HostInfo(
                                        key = o.optString("key"),
                                        hostName = o.optString("hostName", "Host"),
                                        clientCount = o.optInt("clientCount", 0),
                                        serverName = serverName,
                                        mediaTitle = media?.optString("title"),
                                        mediaType = media?.optString("type"),
                                        playing = o.optBoolean("playing", false),
                                        posMs = o.optLong("posMs", 0L)
                                    )
                                )
                            }
                            onHosts?.invoke(list)
                        }

                        // ✅ NEW: messages
                        "notify" -> {
                            val body = msg.optString("text").ifBlank {
                                msg.optString("message").ifBlank { "(message)" }
                            }
                            val fromObj = msg.optJSONObject("from") ?: msg.optJSONObject("by")
                            val fromName = fromObj?.optString("name")?.takeIf { it.isNotBlank() }
                            val fromId = fromObj?.optString("id")?.takeIf { it.isNotBlank() }

                            onMessage?.invoke(ChatMsg(text = body, fromName = fromName, fromId = fromId))
                        }

                        "error" -> {
                            onError?.invoke("${msg.optString("code")}: ${msg.optString("message")}")
                        }
                    }
                } catch (t: Throwable) {
                    Log.e("PlexSyncWs", "Bad WS message: $text", t)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // ignore binary
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                onError?.invoke(t.message ?: "WebSocket failure")
                close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()
            }
        })
    }

    fun startHost() {
        send(JSONObject().apply {
            put("t", "hello")
            put("role", "host")
            put("name", name)
        })
    }

    fun requestHostsList() {
        send(JSONObject().apply { put("t", "listHosts") })
    }

    fun joinAsClient(key: String) {
        send(JSONObject().apply {
            put("t", "hello")
            put("role", "client")
            put("key", key)
            put("name", name)
        })
    }

    // ✅ NEW
    fun sendMessage(text: String) {
        if (text.isBlank()) return
        send(JSONObject().apply {
            put("t", "msg")
            put("text", text)
        })
    }

    private fun send(o: JSONObject) {
        ws?.send(o.toString())
    }

    fun close() {
        ws?.close(1000, "bye")
        ws = null
    }
}
