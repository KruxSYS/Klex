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

    /**
     * Sync servers that are no longer run: the "209 Plex Sync" one, and krex.kruxsys.com, the default
     * of 2.1.0/2.1.1 (named "Krex" by mistake), which never had a DNS record.
     */
    private val RETIRED_HOSTS = setOf("plexsync.209.wf", "krex.kruxsys.com")

    /**
     * Whether a stored address should give way to the build default on upgrade: blank (nothing typed,
     * which older builds stored) or a retired server, in any scheme, case, port or path.
     */
    fun isStale(stored: String?): Boolean {
        val s = stored?.trim().orEmpty()
        if (s.isEmpty()) return true
        val host = s.substringAfter("://", s).substringBefore('/').substringBefore('?').substringBefore(':')
            .trimEnd('.').lowercase(Locale.ROOT)
        return host in RETIRED_HOSTS
    }
}
