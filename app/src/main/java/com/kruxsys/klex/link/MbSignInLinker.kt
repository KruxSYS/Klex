package com.kruxsys.klex.link

import com.kruxsys.klex.emby.EmbyAuth
import com.kruxsys.klex.jellyfin.JellyfinAuth
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.MbDialect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The phone page's sign-in (2.7.1): the same checks as the TV's Connect + Sign in (address, server and
 * version, then `AuthenticateByName`), each failure in the TV's words ([MbSignIn]). It saves nothing:
 * the result waits in [result] for the screen, which stores it exactly like a TV sign-in. The password
 * lives only for the call and is never logged.
 */
class MbSignInLinker(
    private val dialect: MbDialect,
    private val server: Server,
    /** The address to prefill (typed on the TV, else the last one used). */
    private val prefillUrl: () -> String?
) : Linker {

    /** The two server calls, replaceable in tests. Blocking; called on IO. */
    interface Server {
        fun publicInfo(url: String): Pair<JellyfinServerInfo, String?>
        fun byName(url: String, user: String, password: String): JellyfinSignIn
    }

    class Real(private val dialect: MbDialect, private val client: JellyfinClient) : Server {
        override fun publicInfo(url: String) =
            if (dialect == MbDialect.EMBY) EmbyAuth.publicInfo(url, client) else JellyfinAuth.publicInfo(url, client) to null
        override fun byName(url: String, user: String, password: String) =
            if (dialect == MbDialect.EMBY) EmbyAuth.byName(url, client, user, password) else JellyfinAuth.byName(url, client, user, password)
    }

    data class Result(val url: String, val info: JellyfinServerInfo, val signIn: JellyfinSignIn)

    @Volatile var result: Result? = null
        private set

    override val spec: LinkSpec = MbSignIn.spec(dialect)

    override val linkedAs: String? get() = result?.let { MbSignIn.signedInAs(it.signIn, it.url) }

    override fun currentValues(): Map<String, String> =
        prefillUrl()?.takeIf { it.isNotBlank() }?.let { mapOf(LinkSpec.FIELD_URL to it) } ?: emptyMap()

    override suspend fun link(fields: Map<String, String>): String {
        val req = MbSignIn.validate(dialect, fields)
        val (info, product) = try {
            withContext(Dispatchers.IO) { server.publicInfo(req.url) }
        } catch (e: Exception) {
            throw LinkException(MbSignIn.unreachable(dialect, req.url, e))
        }
        MbSignIn.versionProblem(dialect, info, product)?.let { throw LinkException(it) }
        val signIn = try {
            withContext(Dispatchers.IO) { server.byName(req.url, req.user, req.password) }
        } catch (e: Exception) {
            throw LinkException(MbSignIn.signInFailed(e))
        }
        result = Result(req.url, info, signIn)
        return MbSignIn.signedInAs(signIn, req.url)
    }
}
