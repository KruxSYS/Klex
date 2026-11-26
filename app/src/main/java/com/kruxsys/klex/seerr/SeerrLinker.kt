package com.kruxsys.klex.seerr

import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.link.FieldKind
import com.kruxsys.klex.link.LinkException
import com.kruxsys.klex.link.LinkField
import com.kruxsys.klex.link.LinkMethod
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.link.LinkSpec
import com.kruxsys.klex.link.Linker
import com.kruxsys.klex.ui.common.ErrorText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Links the user's Seerr (TV form and phone page). */
class SeerrLinker(private val api: SeerrApi, private val prefs: AppPrefs) : Linker {

    override val spec = LinkSpec(
        service = LinkService.SEERR,
        title = "Link Seerr",
        intro = "Discover and requests come from your own Seerr (Overseerr or Jellyseerr). Enter its address and how to sign in.",
        methods = listOf(
            LinkMethod(SeerrAuth.PLEX.id, "Plex account", "Signs in as whoever is watching, with the Plex account you're signed in with. Seerr must know that Plex user."),
            LinkMethod(SeerrAuth.LOCAL.id, "Seerr account", "A local Seerr account. Only the session is kept, never the password."),
            LinkMethod(SeerrAuth.API_KEY.id, "API key", "Seerr › Settings › General › API key. Requests are made as the key's owner, usually the admin.")
        ),
        fields = listOf(
            LinkField(LinkSpec.FIELD_URL, "Seerr address", FieldKind.URL, hint = "https://seerr.example.com"),
            LinkField(FIELD_EMAIL, "Email", FieldKind.EMAIL, methods = setOf(SeerrAuth.LOCAL.id)),
            LinkField(FIELD_PASSWORD, "Password", FieldKind.PASSWORD, methods = setOf(SeerrAuth.LOCAL.id)),
            LinkField(FIELD_API_KEY, "API key", FieldKind.TEXT, methods = setOf(SeerrAuth.API_KEY.id), secret = true)
        )
    )

    override val linkedAs: String? get() = api.linkedAs

    override fun currentValues(): Map<String, String> = buildMap {
        prefs.seerrUrl?.let { put(LinkSpec.FIELD_URL, it) }
        prefs.seerrAuth?.let { put(LinkSpec.FIELD_METHOD, it) }
    }

    override suspend fun link(fields: Map<String, String>): String = withContext(Dispatchers.IO) {
        try {
            api.link(
                rawUrl = fields[LinkSpec.FIELD_URL],
                method = fields[LinkSpec.FIELD_METHOD].orEmpty(),
                email = fields[FIELD_EMAIL],
                password = fields[FIELD_PASSWORD],
                apiKey = fields[FIELD_API_KEY]
            )
            api.linkedAs ?: "Seerr"
        } catch (e: SeerrException) {
            throw LinkException(e.message ?: "Seerr didn't accept that.")
        } catch (e: Exception) {
            throw LinkException("Couldn't reach Seerr: ${ErrorText.describe(e)}.")
        }
    }

    private companion object {
        const val FIELD_EMAIL = "email"
        const val FIELD_PASSWORD = "password"
        const val FIELD_API_KEY = "apiKey"
    }
}
