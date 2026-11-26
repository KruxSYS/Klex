package com.kruxsys.klex.sync

import java.util.Locale

/** The watch-party server address as typed in Settings. Pure; tested in SyncUrlTest. */
object SyncUrl {

    /**
     * A typed address as a WebSocket URL: trimmed, `wss://` added without a scheme, http(s) turned into
     * ws(s), trailing slashes removed. "" (nothing typed) stays "" (no server). Null when it isn't usable.
     */
    fun normalise(raw: String?): String? {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty()) return ""
        if (s.any { it.isWhitespace() }) return null
        val schemeEnd = s.indexOf("://")
        s = if (schemeEnd < 0) "wss://$s" else {
            val scheme = when (s.substring(0, schemeEnd).lowercase(Locale.ROOT)) {
                "ws", "http" -> "ws"
                "wss", "https" -> "wss"
                else -> return null
            }
            scheme + s.substring(schemeEnd)
        }
        val host = s.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore(':')
        if (host.isEmpty() || host.startsWith('.') || host.endsWith('.')) return null
        while (s.endsWith("/")) s = s.dropLast(1)
        return s
    }
}
