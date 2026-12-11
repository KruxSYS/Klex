package com.kruxsys.klex.link

import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.MbDialect
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * TEST ONLY, opt-in: the TV's "Sign in with your phone" server with the real Jellyfin/Emby sign-in, for a
 * curl (or browser) check against a test rig. Writes the page URL to `-PphoneSignInUrlFile=<file>` and
 * waits up to 3 minutes for a successful post:
 *
 *   ./gradlew testDebugUnitTest --tests '*PhoneSignInLiveTest' -PphoneSignInUrlFile=/tmp/url [-PphoneSignInDialect=emby]
 *
 * Skipped without the property (the normal test run).
 */
class PhoneSignInLiveTest {

    @Test fun waitsForASignInFromCurl() {
        val urlFile = System.getProperty("phoneSignInUrlFile").orEmpty()
        assumeTrue("set -PphoneSignInUrlFile to run", urlFile.isNotBlank())
        val dialect = if (System.getProperty("phoneSignInDialect") == "emby") MbDialect.EMBY else MbDialect.JELLYFIN
        val linker = MbSignInLinker(dialect, MbSignInLinker.Real(dialect, JellyfinClient("Klex test", "klex-live-test-0001", "2.7.1"))) { null }
        val linked = CountDownLatch(1)
        var linkedAs: String? = null
        val server = PhoneLinkServer(linker, object : PhoneLinkServer.Listener {
            override fun onPhoneLinked(linkedAs: String) { linkedAsHolder = linkedAs; linked.countDown() }
            override fun onPhoneLinkStopped(reason: String) { linked.countDown() }
        }, Dispatchers.Unconfined) { println("server: $it") }
        try {
            server.start(InetAddress.getLoopbackAddress())
            File(urlFile).writeText(server.url!!)
            linked.await(3, TimeUnit.MINUTES)
            linkedAs = linkedAsHolder
            assertNotNull("no successful sign-in arrived", linkedAs)
            val r = linker.result!!
            println("signed in as $linkedAs to ${r.info.name} ${r.info.version}, user id ${r.signIn.userId}, token ${r.signIn.token.length} chars")
            assertEquals(linkedAs, MbSignIn.signedInAs(r.signIn, r.url))
        } finally {
            server.stop()
            File(urlFile).delete()
        }
    }

    @Volatile private var linkedAsHolder: String? = null
}
