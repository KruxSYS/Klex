package com.kruxsys.klex.link

/** A service the app can link to with the user's own server. */
enum class LinkService(val id: String) {
    SEERR("seerr"),
    TAUTULLI("tautulli"),
    /** Not linked services: the TV's Jellyfin / Emby sign-in from a phone ([MbSignInLinker], 2.7.1). */
    JELLYFIN_SIGN_IN("jellyfin"),
    EMBY_SIGN_IN("emby");

    companion object {
        fun of(id: String?): LinkService? = entries.firstOrNull { it.id == id }
    }
}

/** One way of signing in (e.g. "API key"). */
data class LinkMethod(val id: String, val label: String, val hint: String? = null)

enum class FieldKind { URL, TEXT, EMAIL, PASSWORD }

/**
 * A form field, shown only for [methods] (all when empty). A [secret] (password, API key) is never
 * prefilled or echoed back; an API key stays readable while typed (TEXT) so it can be checked on a TV.
 */
data class LinkField(
    val name: String,
    val label: String,
    val kind: FieldKind,
    val hint: String? = null,
    val methods: Set<String> = emptySet(),
    val secret: Boolean = kind == FieldKind.PASSWORD
) {
    fun shownFor(method: String) = methods.isEmpty() || method in methods
}

/** What a link form asks for. The same spec drives the TV form and the phone page. */
data class LinkSpec(
    val service: LinkService,
    val title: String,
    val intro: String,
    val methods: List<LinkMethod>,
    val fields: List<LinkField>,
    /** The phone page's submit button and the start of its success line. */
    val submitLabel: String = "Link",
    val doneLabel: String = "Linked as",
    val doneNote: String = "You can close this page; the TV has the link."
) {
    companion object {
        const val FIELD_METHOD = "method"
        const val FIELD_URL = "url"
    }
}

/** A failed link, in words for the user (never containing a secret). */
class LinkException(message: String) : Exception(message)

/** Checks and saves a link. Shared by the TV form and the phone page. */
interface Linker {
    val spec: LinkSpec

    /**
     * Validates [fields] against the server (blocking work belongs on IO inside) and saves the link.
     * Returns "name @ host" for the confirmation; throws [LinkException] with a user-facing reason.
     */
    suspend fun link(fields: Map<String, String>): String

    /** "name @ host" when linked, else null. */
    val linkedAs: String?

    /** Non-secret values to prefill the form with (the URL and method in use). */
    fun currentValues(): Map<String, String> = emptyMap()
}
