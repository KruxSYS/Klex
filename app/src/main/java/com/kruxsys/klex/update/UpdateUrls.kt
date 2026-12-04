package com.kruxsys.klex.update

import java.net.URI

/** Address rules for the update feed and the APK it points at. Pure. */
object UpdateUrls {

    /**
     * [raw] (absolute, or relative like `/downloads/klex-2.6.0.apk`) resolved against [feedUrl].
     * Null when it can't be parsed, isn't http(s), has no host or carries credentials, or is plain
     * http without [allowCleartext] (only builds whose feed was overridden for testing allow that).
     */
    fun resolve(feedUrl: String, raw: String, allowCleartext: Boolean): String? {
        val resolved = try {
            URI(feedUrl.trim()).resolve(raw.trim())
        } catch (_: IllegalArgumentException) {
            return null
        } catch (_: java.net.URISyntaxException) {
            return null
        }
        return resolved.toString().takeIf { allowed(resolved, allowCleartext) }
    }

    /** Whether the feed address itself may be fetched. */
    fun feedAllowed(feedUrl: String, allowCleartext: Boolean): Boolean {
        if (feedUrl.isBlank()) return false
        val uri = try {
            URI(feedUrl.trim())
        } catch (_: java.net.URISyntaxException) {
            return false
        }
        return allowed(uri, allowCleartext)
    }

    private fun allowed(uri: URI, allowCleartext: Boolean): Boolean {
        if (uri.host.isNullOrBlank() || uri.rawUserInfo != null) return false
        return when (uri.scheme?.lowercase()) {
            "https" -> true
            "http" -> allowCleartext
            else -> false
        }
    }
}
