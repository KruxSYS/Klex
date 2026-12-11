package com.kruxsys.klex.link

import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.MbDialect
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.UnknownHostException

class MbSignInTest {

    private val fields = mapOf(LinkSpec.FIELD_URL to "media.example.com", MbSignIn.FIELD_USER to " alice ", MbSignIn.FIELD_PASSWORD to "pw")

    @Test fun specAsksAddressUserPassword() {
        for (d in MbDialect.entries) {
            val spec = MbSignIn.spec(d)
            assertEquals(listOf(LinkSpec.FIELD_URL, MbSignIn.FIELD_USER, MbSignIn.FIELD_PASSWORD), spec.fields.map { it.name })
            assertTrue(spec.fields.single { it.name == MbSignIn.FIELD_PASSWORD }.secret)
            assertEquals(1, spec.methods.size)
            assertTrue(spec.title.contains(d.product))
        }
        assertEquals(LinkService.EMBY_SIGN_IN, MbSignIn.spec(MbDialect.EMBY).service)
    }

    @Test fun pageNeverEchoesThePassword() {
        val html = LinkPage.form(MbSignIn.spec(MbDialect.JELLYFIN), "ABC123", "Wrong user name or password", fields + (MbSignIn.FIELD_PASSWORD to "s3cret"))
        assertFalse(html.contains("s3cret"))
        assertTrue(html.contains("value=\"media.example.com\""))
        assertTrue(html.contains(">Sign in</button>"))
        assertTrue(LinkPage.done(MbSignIn.spec(MbDialect.EMBY), "alice @ host").contains("Signed in as alice @ host"))
    }

    @Test fun validateNormalisesAndTrims() {
        val r = MbSignIn.validate(MbDialect.JELLYFIN, fields)
        assertEquals("http://media.example.com:8096", r.url)
        assertEquals("alice", r.user)
        assertEquals("pw", r.password)
        assertFalse(r.toString().contains("pw"))
        assertEquals("http://emby.example.com:8096", MbSignIn.validate(MbDialect.EMBY, fields + (LinkSpec.FIELD_URL to "emby.example.com:8096/emby")).url)
    }

    @Test fun validateRefusesInTheTvsWords() {
        expect(MbSignIn.NOT_AN_ADDRESS) { MbSignIn.validate(MbDialect.JELLYFIN, fields + (LinkSpec.FIELD_URL to "not an address")) }
        expect("Enter your Emby user name.") { MbSignIn.validate(MbDialect.EMBY, fields + (MbSignIn.FIELD_USER to "  ")) }
    }

    @Test fun errorWording() {
        assertEquals(MbSignIn.WRONG_PASSWORD, MbSignIn.signInFailed(PlexApi.HttpStatusException(401, "x")))
        assertTrue(MbSignIn.signInFailed(PlexApi.HttpStatusException(500, "boom")).startsWith("Sign-in failed ("))
        assertEquals("Can't reach an Emby server at http://h:8096 (no network or the name didn't resolve).",
            MbSignIn.unreachable(MbDialect.EMBY, "http://h:8096", UnknownHostException("h")))
        assertEquals("This is an Emby server. Go back and choose Emby.", MbSignIn.versionProblem(MbDialect.JELLYFIN, info("4.9.5.0"), null))
        assertNull(MbSignIn.versionProblem(MbDialect.JELLYFIN, info("10.11.11"), null))
        assertNull(MbSignIn.versionProblem(MbDialect.EMBY, info("4.10.3.0"), "Emby Server"))
    }

    @Test fun linkerSignsInAndKeepsTheResult() = runBlocking {
        val server = FakeServer()
        val linker = MbSignInLinker(MbDialect.JELLYFIN, server) { "http://media.example.com:8096" }
        assertEquals(mapOf(LinkSpec.FIELD_URL to "http://media.example.com:8096"), linker.currentValues())
        assertNull(linker.linkedAs)
        val linkedAs = linker.link(fields)
        assertEquals("alice @ media.example.com:8096", linkedAs)
        assertEquals("tok", linker.result!!.signIn.token)
        assertEquals("http://media.example.com:8096", linker.result!!.url)
        assertEquals(listOf("alice" to "pw"), server.attempts)
    }

    @Test fun linkerFailuresKeepTheFormRetryable() = runBlocking {
        val server = FakeServer()
        val linker = MbSignInLinker(MbDialect.JELLYFIN, server) { null }
        assertTrue(linker.currentValues().isEmpty())
        expectSuspend(MbSignIn.WRONG_PASSWORD) { linker.link(fields + (MbSignIn.FIELD_PASSWORD to "bad")) }
        assertNull(linker.result)
        server.version = "4.9.5.0"
        expectSuspend("This is an Emby server. Go back and choose Emby.") { linker.link(fields) }
        server.version = null
        expectSuspend("Can't reach a Jellyfin server at http://media.example.com:8096 (no network or the name didn't resolve).") { linker.link(fields) }
        server.version = "10.11.11"
        linker.link(fields) // the same linker works after failures
        assertEquals("u1", linker.result!!.signIn.userId)
    }

    private fun info(v: String) = JellyfinServerInfo("id", "Home", v)

    private inner class FakeServer : MbSignInLinker.Server {
        var version: String? = "10.11.11"
        val attempts = mutableListOf<Pair<String, String>>()
        override fun publicInfo(url: String): Pair<JellyfinServerInfo, String?> =
            (version ?: throw UnknownHostException("media.example.com")).let { info(it) to null }
        override fun byName(url: String, user: String, password: String): JellyfinSignIn {
            attempts += user to password
            if (password != "pw") throw PlexApi.HttpStatusException(401, "Unauthorized")
            return JellyfinSignIn("tok", "u1", user, "srv")
        }
    }

    private fun expect(message: String, block: () -> Unit) {
        try { block(); fail("expected: $message") } catch (e: LinkException) { assertEquals(message, e.message) }
    }

    private suspend fun expectSuspend(message: String, block: suspend () -> Unit) {
        try { block(); fail("expected: $message") } catch (e: LinkException) { assertEquals(message, e.message) }
    }
}
