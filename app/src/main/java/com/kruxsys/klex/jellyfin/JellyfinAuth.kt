package com.kruxsys.klex.jellyfin

import com.kruxsys.klex.PlexApi
import org.json.JSONObject
import java.io.IOException

/** A Jellyfin server as `/System/Info/Public` describes it. */
data class JellyfinServerInfo(val id: String, val name: String, val version: String)

/** A successful sign-in. */
data class JellyfinSignIn(val token: String, val userId: String, val userName: String, val serverId: String?)

/** A Quick Connect request: show [code], poll with [secret]. */
data class JellyfinQuickConnect(val secret: String, val code: String)

/** Sign-in and token checks; blocking (Dispatchers.IO). Passwords are sent once and never kept. */
object JellyfinAuth {

    /** `GET /System/Info/Public` (no auth). */
    fun publicInfo(baseUrl: String, client: JellyfinClient): JellyfinServerInfo = parseServerInfo(JellyfinHttp.obj(JellyfinHttp.get(baseUrl, "/System/Info/Public", client, null)))

    fun parseServerInfo(o: JSONObject): JellyfinServerInfo {
        val id = o.str("Id") ?: throw IOException("Not a Jellyfin server")
        return JellyfinServerInfo(id = id, name = o.str("ServerName") ?: "Jellyfin", version = o.str("Version") ?: "")
    }

    /** `GET /QuickConnect/Enabled`: false when the server has it off. */
    fun quickConnectEnabled(baseUrl: String, client: JellyfinClient): Boolean =
        JellyfinHttp.get(baseUrl, "/QuickConnect/Enabled", client, null) == true

    /** `POST /QuickConnect/Initiate`; null when Quick Connect is off (401). */
    fun initiate(baseUrl: String, client: JellyfinClient): JellyfinQuickConnect? = try {
        val o = JellyfinHttp.obj(JellyfinHttp.post(baseUrl, "/QuickConnect/Initiate", client, null))
        JellyfinQuickConnect(secret = o.str("Secret") ?: throw IOException("No Quick Connect secret"), code = o.str("Code") ?: throw IOException("No Quick Connect code"))
    } catch (e: PlexApi.HttpStatusException) {
        if (e.code == 401 || e.code == 403) null else throw e
    }

    /** `GET /QuickConnect/Connect?secret=`: true once the code was approved. */
    fun isApproved(baseUrl: String, client: JellyfinClient, secret: String): Boolean =
        JellyfinHttp.obj(JellyfinHttp.get(baseUrl, "/QuickConnect/Connect?secret=${JellyfinQuery.enc(secret)}", client, null)).optBoolean("Authenticated", false)

    fun withQuickConnect(baseUrl: String, client: JellyfinClient, secret: String): JellyfinSignIn =
        parseSignIn(JellyfinHttp.obj(JellyfinHttp.post(baseUrl, "/Users/AuthenticateWithQuickConnect", client, null, JSONObject().put("Secret", secret))))

    /** `POST /Users/AuthenticateByName`. A wrong name or password is HTTP 401. */
    fun byName(baseUrl: String, client: JellyfinClient, user: String, password: String): JellyfinSignIn =
        parseSignIn(
            JellyfinHttp.obj(
                JellyfinHttp.post(baseUrl, "/Users/AuthenticateByName", client, null, JSONObject().put("Username", user).put("Pw", password))
            )
        )

    fun parseSignIn(o: JSONObject): JellyfinSignIn {
        val token = o.str("AccessToken") ?: throw IOException("No token in the sign-in reply")
        val user = o.optJSONObject("User") ?: throw IOException("No user in the sign-in reply")
        return JellyfinSignIn(
            token = token,
            userId = user.str("Id") ?: throw IOException("No user id in the sign-in reply"),
            userName = user.str("Name") ?: "Jellyfin user",
            serverId = o.str("ServerId") ?: user.str("ServerId")
        )
    }

    enum class TokenCheck { VALID, REJECTED, UNKNOWN }

    /** `GET /Users/Me`: REJECTED only on 401 (the token is dropped then); unreachable is UNKNOWN (kept). */
    fun check(baseUrl: String, client: JellyfinClient, token: String): TokenCheck = try {
        JellyfinHttp.get(baseUrl, "/Users/Me", client, token)
        TokenCheck.VALID
    } catch (e: PlexApi.HttpStatusException) {
        if (e.code == 401) TokenCheck.REJECTED else TokenCheck.UNKNOWN
    } catch (_: Exception) {
        TokenCheck.UNKNOWN
    }

    /** `POST /Sessions/Logout`: ends this device's session on the server (best effort). */
    fun logout(baseUrl: String, client: JellyfinClient, token: String) {
        runCatching { JellyfinHttp.post(baseUrl, "/Sessions/Logout", client, token) }
    }
}
