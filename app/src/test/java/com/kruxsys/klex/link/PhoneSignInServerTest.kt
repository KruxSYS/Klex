package com.kruxsys.klex.link

import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.MbDialect
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** The TV's "Sign in with your phone" over real HTTP on loopback: the page, a wrong password, a retry. */
class PhoneSignInServerTest {

    private val linked = CountDownLatch(1)
    @Volatile private var linkedAs: String? = null
    private val logs = mutableListOf<String>()

    private val fakeJellyfin = object : MbSignInLinker.Server {
        override fun publicInfo(url: String) = JellyfinServerInfo("srv", "Home", "10.11.11") to null
        override fun byName(url: String, user: String, password: String): JellyfinSignIn {
            if (password != "right-pw") throw PlexApi.HttpStatusException(401, "Unauthorized")
            return JellyfinSignIn("tok", "u1", user, "srv")
        }
    }
    private val linker = MbSignInLinker(MbDialect.JELLYFIN, fakeJellyfin) { "http://media.example.com:8096" }
    private val server = PhoneLinkServer(linker, object : PhoneLinkServer.Listener {
        override fun onPhoneLinked(linkedAs: String) { this@PhoneSignInServerTest.linkedAs = linkedAs; linked.countDown() }
        override fun onPhoneLinkStopped(reason: String) {}
    }, Dispatchers.Unconfined) { synchronized(logs) { logs += it } }

    @After fun tearDown() = server.stop()

    @Test fun signInThroughThePhonePage() {
        server.start(InetAddress.getLoopbackAddress())
        val url = server.url!!
        val base = url.substringBefore("/link")

        // Without the code: nothing.
        assertEquals(404, get("$base/link?c=WRONG1").first)

        // The page: the address prefilled, no password.
        val (status, page) = get(url)
        assertEquals(200, status)
        assertTrue(page.contains("value=\"http://media.example.com:8096\""))
        assertTrue(page.contains("type=\"password\""))

        // A wrong password: the TV's words, the same code, the password not echoed, nothing linked.
        val (s2, wrong) = post(base, mapOf("c" to server.code, "method" to "password", "url" to "media.example.com", "user" to "alice", "password" to "bad-pw"))
        assertEquals(200, s2)
        assertTrue(wrong.contains(MbSignIn.WRONG_PASSWORD))
        assertTrue(wrong.contains("value=\"${server.code}\""))
        assertFalse(wrong.contains("bad-pw"))
        assertNull(linker.result)

        // The retry with the same code signs in; the TV hears about it once.
        val (s3, done) = post(base, mapOf("c" to server.code, "method" to "password", "url" to "media.example.com", "user" to "alice", "password" to "right-pw"))
        assertEquals(200, s3)
        assertTrue(done.contains("Signed in as alice @ media.example.com:8096"))
        assertTrue(linked.await(5, TimeUnit.SECONDS))
        assertEquals("alice @ media.example.com:8096", linkedAs)
        assertEquals("tok", linker.result!!.signIn.token)

        // Closed after the sign-in; no value ever logged.
        assertTrue(runCatching { get(url) }.isFailure)
        synchronized(logs) { assertFalse(logs.any { it.contains("pw") || it.contains("alice") }) }
    }

    private fun get(url: String): Pair<Int, String> = (URL(url).openConnection() as HttpURLConnection).run {
        connectTimeout = 3000; readTimeout = 5000
        val code = responseCode
        code to ((if (code < 400) inputStream else errorStream)?.bufferedReader()?.readText().orEmpty())
    }

    private fun post(base: String, form: Map<String, String>): Pair<Int, String> = (URL("$base/link").openConnection() as HttpURLConnection).run {
        connectTimeout = 3000; readTimeout = 5000
        requestMethod = "POST"; doOutput = true
        setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
        outputStream.use { it.write(form.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }.toByteArray()) }
        val code = responseCode
        code to ((if (code < 400) inputStream else errorStream)?.bufferedReader()?.readText().orEmpty())
    }
}
