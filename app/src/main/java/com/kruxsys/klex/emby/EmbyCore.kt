package com.kruxsys.klex.emby

import com.kruxsys.klex.jellyfin.JellyfinServerInfo
import com.kruxsys.klex.jellyfin.JellyfinUrl
import com.kruxsys.klex.jellyfin.JellyfinVersion
import org.json.JSONObject

/** What the user types as the Emby address, made into a base URL (without Emby's own `/emby` API path). */
object EmbyUrl {
    /**
     * As [JellyfinUrl.normalise] (no scheme → `http://`, no port either → 8096, `/web…` dropped), and a
     * trailing `/emby` (the API's path, which Klex adds itself) dropped too.
     */
    fun normalise(input: String?): String? {
        val url = JellyfinUrl.normalise(input) ?: return null
        return url.replace(Regex("(?i)/emby(/web(/index\\.html)?)?$"), "")
    }
}

/**
 * Emby versions Klex works with: 4.8 and later (checked: 4.9.5.0 and 4.10.3.0; 4.8 brought the chapter
 * markers). A 10.x/12.x version is Jellyfin's numbering: the user picked the wrong kind of server.
 */
object EmbyVersion {
    val MINIMUM = listOf(4, 8, 0)
    const val MINIMUM_LABEL = "4.8"

    fun isSupported(version: String?): Boolean {
        val v = JellyfinVersion.parse(version) ?: return false
        if (v[0] >= 10) return false
        for (i in 0 until 3) {
            if (v[i] != MINIMUM[i]) return v[i] > MINIMUM[i]
        }
        return true
    }

    /** Why a server can't be used, in plain words, or null when it can. */
    fun problem(version: String?, productName: String? = null): String? {
        val v = JellyfinVersion.parse(version)
        return when {
            v == null -> "This doesn't look like an Emby server."
            productName?.contains("jellyfin", ignoreCase = true) == true || v[0] >= 10 ->
                "This is a Jellyfin server. Go back and choose Jellyfin."
            !isSupported(version) -> "Emby $version is too old. Klex needs Emby $MINIMUM_LABEL or later."
            else -> null
        }
    }

    /** `/System/Info/Public`'s `ProductName` (Jellyfin sends one; Emby doesn't). */
    fun productName(o: JSONObject): String? = o.optString("ProductName").takeIf { it.isNotBlank() }
}

/** Emby's `/System/Info/Public` has the same shape as Jellyfin's. */
typealias EmbyServerInfo = JellyfinServerInfo
