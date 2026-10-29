package com.example.plexsync

import okhttp3.FormBody
import okhttp3.Request
import org.w3c.dom.Element
import javax.xml.parsers.DocumentBuilderFactory

/** A member of the account's Plex Home. */
data class HomeUser(
    val id: String,
    val title: String,
    val admin: Boolean,
    /** Needs a PIN to switch to. */
    val protected: Boolean
) {
    /** The note beside the name in the user pickers ("owner · PIN"), or null. */
    val badge: String?
        get() = listOfNotNull("owner".takeIf { admin }, "PIN".takeIf { protected }).joinToString(" · ").ifBlank { null }
}

/**
 * Plex Home users (plex.tv): list the household and switch to one, which gives that user's own token
 * (their watched state, Continue Watching and server access). Always called with the account owner's
 * token, kept aside (AppPrefs.accountToken), so switching back works from any user. Blocking; call on IO.
 */
object PlexHome {

    class WrongPinException : Exception("Wrong PIN")

    fun users(accountToken: String, clientId: String): List<HomeUser> {
        val req = Request.Builder()
            .url("https://plex.tv/api/home/users")
            .plexTvHeaders(accountToken, clientId)
            .get()
            .build()
        val body = PlexHttp.client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(body.byteInputStream())
        val nodes = doc.getElementsByTagName("User")
        return (0 until nodes.length).mapNotNull { i ->
            val e = nodes.item(i) as? Element ?: return@mapNotNull null
            val id = e.getAttribute("id").ifBlank { return@mapNotNull null }
            HomeUser(
                id = id,
                title = e.getAttribute("title").ifBlank { e.getAttribute("username").ifBlank { "User" } },
                admin = e.getAttribute("admin") == "1",
                protected = e.getAttribute("protected") == "1"
            )
        }
    }

    /** The token to use as [user]; [pin] for a protected one. */
    fun switchTo(accountToken: String, clientId: String, user: HomeUser, pin: String?): String {
        val url = "https://plex.tv/api/home/users/${user.id}/switch" +
                (pin?.let { "?pin=" + java.net.URLEncoder.encode(it, "UTF-8") } ?: "")
        val req = Request.Builder()
            .url(url)
            .plexTvHeaders(accountToken, clientId)
            .post(FormBody.Builder().build())
            .build()
        val body = PlexHttp.client.newCall(req).execute().use { resp ->
            // Only a PIN that was sent can be wrong; otherwise it's the account's sign-in being refused.
            if ((resp.code == 401 || resp.code == 403) && pin != null) throw WrongPinException()
            if (resp.code == 401 || resp.code == 403) throw IllegalStateException("plex.tv refused the switch (HTTP ${resp.code}); try signing in again")
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body.string()
        }
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(body.byteInputStream())
        val root = doc.documentElement
        return root.getAttribute("authenticationToken").ifBlank { root.getAttribute("authToken") }
            .ifBlank { throw IllegalStateException("no token in the reply") }
    }

    private fun Request.Builder.plexTvHeaders(token: String, clientId: String) = this
        .header("X-Plex-Token", token)
        .header("X-Plex-Client-Identifier", clientId)
        .header("X-Plex-Product", "PlexSync")
        .header("Accept", "application/xml")
}
