package com.kruxsys.klex.link

import kotlin.coroutines.CoroutineContext
import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.SecureRandom
import kotlin.random.asKotlinRandom

/**
 * "Link from phone": a one-shot HTTP server on the TV's LAN address, so a long URL and API key can be
 * typed on a phone instead of with the remote.
 *
 * - Binds only to the LAN IPv4 address of the active network (never 0.0.0.0), on a random free port.
 * - Every request must carry the one-time [code] (`/link?c=CODE`, or `c` in the posted form); anything
 *   else gets a 404 without the form.
 * - The posted form is checked by the same [Linker] as the TV form. It stops after a successful link,
 *   after [TIMEOUT_MS], or when [stop] is called (the screen closes).
 * - One connection at a time, small requests only ([LinkHttp.MAX_REQUEST_BYTES]). Field values are
 *   never logged.
 */
class PhoneLinkServer(
    private val linker: Linker,
    private val listener: Listener,
    /** Where the listener is called (main; a JVM test passes its own) and the log (never field values). */
    private val callbackContext: CoroutineContext = Dispatchers.Main,
    private val log: (String) -> Unit = { Log.i(TAG, it) }
) {
    interface Listener {
        /** Called on the main thread when the phone linked the service. */
        fun onPhoneLinked(linkedAs: String)
        /** Called on the main thread when the server stopped by itself (timeout or a socket error). */
        fun onPhoneLinkStopped(reason: String)
    }

    companion object {
        private const val TAG = "KlexLink"
        const val TIMEOUT_MS = 10 * 60_000L
        private const val SOCKET_TIMEOUT_MS = 15_000

        /** The device's IPv4 address on the active network, or null without one (no LAN, or IPv6 only). */
        fun lanAddress(context: Context): Inet4Address? {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
            val props = cm.getLinkProperties(cm.activeNetwork) ?: return null
            return props.linkAddresses.map { it.address }
                .filterIsInstance<Inet4Address>()
                .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
        }
    }

    val code: String = LinkHttp.newCode(SecureRandom().asKotlinRandom())

    @Volatile private var socket: ServerSocket? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var acceptJob: Job? = null
    @Volatile private var finished = false

    /** The URL to show (and put in the QR code); valid after [start]. */
    var url: String? = null
        private set

    /** Starts listening on [address]. Throws an IOException when the port can't be opened. */
    fun start(address: InetAddress) {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(address, 0), 4)
        socket = server
        url = "http://${address.hostAddress}:${server.localPort}/link?c=$code"
        log("phone link server up for ${linker.spec.service.id} on port ${server.localPort}")
        acceptJob = scope.launch {
            launch {
                kotlinx.coroutines.delay(TIMEOUT_MS)
                finish("The phone link timed out. Start it again to get a new code.")
            }
            while (!finished) {
                val client = try { server.accept() } catch (_: SocketException) { break }
                // One connection at a time: a phone posts once; the next waits.
                runCatching { handle(client) }.onFailure { log("phone link request failed: ${it.javaClass.simpleName}") }
                runCatching { client.close() }
            }
        }
    }

    /** Stops the server (idempotent). No callback. */
    fun stop() {
        closeSocket()
        scope.cancel()
    }

    /** Closes the port so nothing more is accepted; the running coroutine may still report. */
    private fun closeSocket(): Boolean {
        if (finished) return false
        finished = true
        runCatching { socket?.close() }
        socket = null
        return true
    }

    /** Timeout: close, tell the screen, then end the scope (cancelling last, so the callback runs). */
    private suspend fun finish(reason: String) {
        if (!closeSocket()) return
        withContext(callbackContext) { listener.onPhoneLinkStopped(reason) }
        scope.cancel()
    }

    private suspend fun handle(client: Socket) {
        client.soTimeout = SOCKET_TIMEOUT_MS
        val input = client.getInputStream()
        val head = readHead(input) ?: return respond(client, 400, LinkPage.message("Bad request", "That wasn't a request this page understands."))
        val lines = head.split("\r\n")
        val req = LinkHttp.parseRequestLine(lines.firstOrNull())
            ?: return respond(client, 400, LinkPage.message("Bad request", "That wasn't a request this page understands."))
        val headers = LinkHttp.parseHeaders(lines.drop(1))
        val spec = linker.spec
        when {
            req.path == "/link" && req.method == "GET" -> {
                if (!LinkHttp.codeMatches(code, req.query["c"])) return notFound(client)
                respond(client, 200, LinkPage.form(spec, code, values = linker.currentValues()))
            }
            req.path == "/link" && req.method == "POST" -> {
                val length = headers["content-length"]?.toIntOrNull()
                if (length == null || length < 0 || length + head.length > LinkHttp.MAX_REQUEST_BYTES) {
                    return respond(client, 413, LinkPage.message(spec.title, "That form was too large."))
                }
                val form = LinkHttp.parseForm(String(readExactly(input, length), Charsets.UTF_8))
                if (!LinkHttp.codeMatches(code, form["c"] ?: req.query["c"])) return notFound(client)
                val fields = form - "c"
                val linkedAs = try {
                    linker.link(fields)
                } catch (e: LinkException) {
                    return respond(client, 200, LinkPage.form(spec, code, e.message ?: "That didn't work.", fields))
                }
                respond(client, 200, LinkPage.done(spec, linkedAs))
                if (closeSocket()) {
                    withContext(callbackContext) { listener.onPhoneLinked(linkedAs) }
                    scope.cancel()
                }
            }
            else -> notFound(client)
        }
    }

    private fun notFound(client: Socket) =
        respond(client, 404, LinkPage.message("Not found", "Scan the code on the TV again."))

    private fun respond(client: Socket, status: Int, html: String) {
        val body = html.toByteArray(Charsets.UTF_8)
        val reason = when (status) { 200 -> "OK"; 400 -> "Bad Request"; 404 -> "Not Found"; 413 -> "Payload Too Large"; else -> "Error" }
        val out = BufferedOutputStream(client.getOutputStream())
        out.write(
            ("HTTP/1.1 $status $reason\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Referrer-Policy: no-referrer\r\n" +
                "X-Content-Type-Options: nosniff\r\n" +
                "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; form-action 'self'\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
        )
        out.write(body)
        out.flush()
    }

    /** The request head up to the blank line (without it), or null when it's over the size cap. */
    private fun readHead(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var matched = 0
        val end = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
        while (buf.size() < LinkHttp.MAX_REQUEST_BYTES) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            matched = if (b.toByte() == end[matched]) matched + 1 else if (b.toByte() == end[0]) 1 else 0
            if (matched == 4) return String(buf.toByteArray(), 0, buf.size() - 4, Charsets.ISO_8859_1)
        }
        return null
    }

    private fun readExactly(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(out, read, length - read)
            if (n < 0) break
            read += n
        }
        return if (read == length) out else out.copyOf(read)
    }
}
