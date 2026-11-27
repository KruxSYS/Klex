package com.kruxsys.klex.tautulli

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

/** Links the user's Tautulli (TV form and phone page). */
class TautulliLinker(private val client: TautulliClient, private val prefs: AppPrefs) : Linker {

    override val spec = LinkSpec(
        service = LinkService.TAUTULLI,
        title = "Link Tautulli",
        intro = "Activity shows what's playing on your Plex server and what was watched, from your own Tautulli.",
        methods = listOf(
            LinkMethod(TautulliClient.MODE_API_KEY, "API key", "Tautulli › Settings › Web Interface › API key. The key stays on this device, encrypted."),
            LinkMethod(TautulliClient.MODE_PROXY, "Proxy script", "server/tautulli-status.php from the Klex repository, on your web server. It holds the key; the app sends only your Plex token.")
        ),
        fields = listOf(
            LinkField(LinkSpec.FIELD_URL, "Address", FieldKind.URL, hint = "https://tautulli.example.com"),
            LinkField(FIELD_API_KEY, "API key", FieldKind.TEXT, methods = setOf(TautulliClient.MODE_API_KEY), secret = true)
        )
    )

    override val linkedAs: String? get() = client.linkedAs

    override fun currentValues(): Map<String, String> = buildMap {
        prefs.tautulliUrl?.let { put(LinkSpec.FIELD_URL, it) }
        prefs.tautulliMode?.let { put(LinkSpec.FIELD_METHOD, it) }
    }

    override suspend fun link(fields: Map<String, String>): String = withContext(Dispatchers.IO) {
        try {
            client.link(
                rawUrl = fields[LinkSpec.FIELD_URL],
                mode = fields[LinkSpec.FIELD_METHOD].orEmpty(),
                apiKey = fields[FIELD_API_KEY],
                plexToken = prefs.activeToken
            )
        } catch (e: TautulliException) {
            throw LinkException(e.message ?: "Tautulli didn't accept that.")
        } catch (e: Exception) {
            throw LinkException("Couldn't reach Tautulli: ${ErrorText.describe(e)}.")
        }
    }

    private companion object {
        const val FIELD_API_KEY = "apiKey"
    }
}
