package com.kruxsys.klex.link

import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.emby.EmbyUrl
import com.kruxsys.klex.emby.EmbyVersion
import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinSignIn
import com.kruxsys.klex.jellyfin.JellyfinUrl
import com.kruxsys.klex.jellyfin.JellyfinVersion
import com.kruxsys.klex.jellyfin.MbDialect
import com.kruxsys.klex.ui.common.ErrorText

/**
 * Jellyfin / Emby password sign-in, in words shared by the TV form and the phone page (2.7.1: "Sign in
 * with your phone" on TV). Pure, so the TV and the phone always say the same thing (`MbSignInTest`).
 */
object MbSignIn {
    const val FIELD_USER = "user"
    const val FIELD_PASSWORD = "password"

    fun service(d: MbDialect) = if (d == MbDialect.EMBY) LinkService.EMBY_SIGN_IN else LinkService.JELLYFIN_SIGN_IN

    /** The phone form: address, user name, password (one method, so no method choice shows). */
    fun spec(d: MbDialect) = LinkSpec(
        service = service(d),
        title = "Sign in to ${d.product}",
        intro = "Klex on your TV signs in to your ${d.product} server with these. The password goes only to the TV and your server.",
        methods = listOf(LinkMethod("password", "Password")),
        fields = listOf(
            LinkField(LinkSpec.FIELD_URL, "Server address", FieldKind.URL, hint = "host:8096 or https://media.example.com"),
            LinkField(FIELD_USER, "User name", FieldKind.TEXT),
            LinkField(FIELD_PASSWORD, "Password", FieldKind.PASSWORD)
        ),
        submitLabel = "Sign in",
        doneLabel = "Signed in as",
        doneNote = "You can close this page; the TV carries on."
    )

    fun normaliseUrl(d: MbDialect, raw: String?): String? =
        if (d == MbDialect.EMBY) EmbyUrl.normalise(raw) else JellyfinUrl.normalise(raw)

    const val NOT_AN_ADDRESS = "That isn't a server address. Try host:8096 or https://media.example.com"
    const val WRONG_PASSWORD = "Wrong user name or password"

    fun emptyUser(d: MbDialect) = "Enter your ${d.product} user name."

    data class Request(val url: String, val user: String, val password: String) {
        override fun toString() = "Request(url=$url, user=…, password=…)" // ✅ never a password in a log line
    }

    /** The posted fields as a request, or a [LinkException] with the TV's wording. */
    fun validate(d: MbDialect, fields: Map<String, String>): Request {
        val url = normaliseUrl(d, fields[LinkSpec.FIELD_URL]) ?: throw LinkException(NOT_AN_ADDRESS)
        val user = fields[FIELD_USER]?.trim().orEmpty()
        if (user.isEmpty()) throw LinkException(emptyUser(d))
        return Request(url, user, fields[FIELD_PASSWORD].orEmpty())
    }

    /** No server answered at [url]. */
    fun unreachable(d: MbDialect, url: String, e: Throwable) =
        "Can't reach ${if (d == MbDialect.EMBY) "an" else "a"} ${d.product} server at $url (${ErrorText.describe(e)})."

    /** Why this server can't be used (wrong product, too old), or null. */
    fun versionProblem(d: MbDialect, info: JellyfinServerInfo, product: String?): String? =
        if (d == MbDialect.EMBY) EmbyVersion.problem(info.version, product)
        else if ((JellyfinVersion.parse(info.version)?.first() ?: 10) < 10) "This is an Emby server. Go back and choose Emby."
        else JellyfinVersion.problem(info.version)

    /** A failed `AuthenticateByName`. */
    fun signInFailed(e: Throwable) =
        if ((e as? PlexApi.HttpStatusException)?.code == 401) WRONG_PASSWORD else "Sign-in failed (${ErrorText.describe(e)})"

    /** What the phone sees on success: "name @ host". */
    fun signedInAs(signIn: JellyfinSignIn, url: String) = LinkHttp.linkedAs(signIn.userName, url)
}
