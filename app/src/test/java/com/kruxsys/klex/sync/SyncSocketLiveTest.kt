package com.kruxsys.klex.sync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The app's real SyncSocket + SyncProtocol.auth against a running Klex sync server (no Origin header,
 * OkHttp's own handshake, exactly as on a TV). Skipped unless a server is given:
 *
 *   ./gradlew testDebugUnitTest --tests '*SyncSocketLiveTest*' -PsyncTestUrl=ws://dind:8899/ [-PsyncTestToken=…]
 *
 * With a token the server accepts (the mock stack's fake accounts) the reply must be ok; with none, a
 * made-up token is sent and the server must still answer `auth` (ok=false, after asking plex.tv).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncSocketLiveTest {

    private val url = System.getProperty("syncTestUrl").orEmpty()
    private val token = System.getProperty("syncTestToken").orEmpty()
    private val main = Executors.newSingleThreadExecutor { r -> Thread(r, "test-main") }
    private val mainDispatcher = main.asCoroutineDispatcher()
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        assumeTrue("set -PsyncTestUrl to run against a sync server", url.isNotBlank())
        Dispatchers.setMain(mainDispatcher)
        scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    }

    @After
    fun tearDown() {
        if (url.isBlank()) return
        scope.cancel()
        Dispatchers.resetMain()
        main.shutdownNow()
    }

    @Test
    fun connectsAndAuthenticates() {
        for (path in listOf("", "/ws")) {
            val target = url.trimEnd('/') + path
            val messages = mutableListOf<JSONObject>()
            val gotAuth = CountDownLatch(1)
            var opened = false
            var lost: String? = null
            val listener = object : SyncSocket.Listener {
                override fun onSocketOpen() { opened = true }
                override fun onSocketMessage(msg: JSONObject) {
                    synchronized(messages) { messages += msg }
                    if (msg.optString("t") == "auth") gotAuth.countDown()
                }
                override fun shouldReconnect(terminal: Boolean) = false
                override fun onSocketLost(reason: String, retrying: Boolean) { lost = reason; gotAuth.countDown() }
                override fun onReconnectDue() {}
            }
            val sentToken = token.ifBlank { "not-a-real-plex-token-0000" }
            val socket = SyncSocket({ target }, scope, listener) { SyncProtocol.auth(sentToken) }
            scope.launchOnMain { socket.send(SyncProtocol.listHosts()) }
            assertTrue("no auth reply from $target (lost: $lost)", gotAuth.await(20, TimeUnit.SECONDS))
            assertTrue("socket to $target never opened (lost: $lost)", opened)
            val types = synchronized(messages) { messages.map { it.optString("t") } }
            assertEquals("first message from $target: $types", "welcome", types.first())
            val auth = synchronized(messages) { messages.first { it.optString("t") == "auth" } }
            if (token.isNotBlank()) {
                assertTrue("auth refused at $target: $auth", auth.optBoolean("ok"))
                assertTrue("no servers in $auth", (auth.optJSONArray("servers")?.length() ?: 0) > 0)
            } else {
                assertTrue("a made-up token was accepted at $target: $auth", !auth.optBoolean("ok", true))
            }
            println("SyncSocketLiveTest $target -> $types, auth=$auth")
            scope.launchOnMain { socket.release() }
        }
    }

    private fun CoroutineScope.launchOnMain(block: () -> Unit) {
        val done = CountDownLatch(1)
        launch { try { block() } finally { done.countDown() } }
        done.await(5, TimeUnit.SECONDS)
    }
}
