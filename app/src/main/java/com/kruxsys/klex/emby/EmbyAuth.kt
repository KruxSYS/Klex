package com.kruxsys.klex.emby

import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.jellyfin.JellyfinAuth
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.JellyfinHttp
import com.kruxsys.klex.jellyfin.JellyfinQuery
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.MbDialect
import org.json.JSONObject

/**
 * Emby sign-in: user name + password only (no Quick Connect; Emby Connect is out of scope). Replies have
 * Jellyfin's shapes, so its parsers are reused.
 */
object EmbyAuth {
    private val E = MbDialect.EMBY

    /** `GET /emby/System/Info/Public` (no auth), plus its ProductName (Jellyfin has one) for a wrong pick. */
    fun publicInfo(baseUrl: String, client: JellyfinClient): Pair<EmbyServerInfo, String?> {
        val o = JellyfinHttp.obj(JellyfinHttp.get(baseUrl, "/System/Info/Public", client, null, E))
        return JellyfinAuth.parseServerInfo(o).let { it.copy(name = if (o.has("ServerName")) it.name else "Emby") } to EmbyVersion.productName(o)
    }

    /** `POST /emby/Users/AuthenticateByName`. A wrong name or password is HTTP 401. */
    fun byName(baseUrl: String, client: JellyfinClient, user: String, password: String): JellyfinSignIn =
        JellyfinAuth.parseSignIn(
            JellyfinHttp.obj(JellyfinHttp.post(baseUrl, "/Users/AuthenticateByName", client, null, JSONObject().put("Username", user).put("Pw", password), E))
        ).let { it.copy(userName = it.userName.takeUnless { n -> n == "Jellyfin user" } ?: "Emby user") }

    /**
     * `GET /emby/Users/{id}` (Emby has no `/Users/Me`): REJECTED only on 401 (the token is dropped then);
     * unreachable is UNKNOWN (kept).
     */
    fun check(baseUrl: String, client: JellyfinClient, token: String, userId: String): JellyfinAuth.TokenCheck = try {
        JellyfinHttp.get(baseUrl, "/Users/${JellyfinQuery.enc(userId)}", client, token, E)
        JellyfinAuth.TokenCheck.VALID
    } catch (e: PlexApi.HttpStatusException) {
        if (e.code == 401) JellyfinAuth.TokenCheck.REJECTED else JellyfinAuth.TokenCheck.UNKNOWN
    } catch (_: Exception) {
        JellyfinAuth.TokenCheck.UNKNOWN
    }

    /** `POST /emby/Sessions/Logout`: ends the token on the server (Emby keeps old tokens otherwise). */
    fun logout(baseUrl: String, client: JellyfinClient, token: String) {
        runCatching { JellyfinHttp.post(baseUrl, "/Sessions/Logout", client, token, dialect = E) }
    }
}
