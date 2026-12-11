package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import com.kruxsys.klex.jellyfin.MbDialect
import org.json.JSONArray
import org.json.JSONObject

/**
 * One signed-in place media comes from (2.7.0: several at once). At most one Plex account (with its
 * servers, the selected one browsed as before) plus any number of Jellyfin and Emby servers, one sign-in
 * per server. [id] is `plex`, or the server's room scope `jf:<ServerId>` / `emby:<ServerId>` (the same
 * string as its [com.kruxsys.klex.PlexServer.clientIdentifier]). No secrets here: Plex's token stays where it
 * always was (`plexToken`), the others' in the Keystore-encrypted store under `token.<id>`.
 */
data class Source(
    val id: String,
    val kind: Backend,
    /** Jellyfin / Emby: the address the user entered (base URL). */
    val url: String? = null,
    val userId: String? = null,
    val userName: String? = null,
    /** Jellyfin / Emby: the server's own id (without the prefix). */
    val serverId: String? = null,
    val serverName: String? = null
) {
    val isPlex: Boolean get() = kind == Backend.PLEX

    /** Jellyfin or Emby. */
    val dialect: MbDialect? get() = when (kind) {
        Backend.JELLYFIN -> MbDialect.JELLYFIN
        Backend.EMBY -> MbDialect.EMBY
        Backend.PLEX -> null
    }

    /** "Plex", "Jellyfin", "Emby". */
    val kindLabel: String get() = when (kind) {
        Backend.PLEX -> "Plex"
        Backend.JELLYFIN -> "Jellyfin"
        Backend.EMBY -> "Emby"
    }

    /** The small tag on rail items and version lines: "PLEX" / "JF" / "EMBY". */
    val tag: String get() = when (kind) {
        Backend.PLEX -> "PLEX"
        Backend.JELLYFIN -> "JF"
        Backend.EMBY -> "EMBY"
    }

    /** What lists show: "Jellyfin · Den" (the server's name), or just "Plex". */
    val label: String get() = serverName?.takeIf { it.isNotBlank() && !isPlex }?.let { "$kindLabel · $it" } ?: kindLabel

    companion object {
        const val PLEX_ID = "plex"

        fun plex() = Source(id = PLEX_ID, kind = Backend.PLEX)

        fun mediaBrowser(dialect: MbDialect, url: String, userId: String, userName: String, serverId: String, serverName: String) = Source(
            id = dialect.serverKey(serverId),
            kind = if (dialect == MbDialect.EMBY) Backend.EMBY else Backend.JELLYFIN,
            url = url,
            userId = userId,
            userName = userName,
            serverId = serverId,
            serverName = serverName
        )

        private fun kindOf(name: String?): Backend? = when (name) {
            "plex" -> Backend.PLEX
            "jellyfin" -> Backend.JELLYFIN
            "emby" -> Backend.EMBY
            else -> null
        }

        private fun nameOf(kind: Backend) = when (kind) {
            Backend.PLEX -> "plex"
            Backend.JELLYFIN -> "jellyfin"
            Backend.EMBY -> "emby"
        }

        /** The stored list; a broken entry is left out (never the whole list). */
        fun listFromJson(text: String?): List<Source> {
            val arr = runCatching { JSONArray(text ?: return emptyList()) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val kind = kindOf(o.optString("kind")) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                fun s(n: String) = o.optString(n).takeIf { o.has(n) && it.isNotBlank() }
                Source(id, kind, s("url"), s("userId"), s("userName"), s("serverId"), s("serverName"))
                    .takeIf { kind == Backend.PLEX || (it.url != null && it.userId != null) }
            }.distinctBy { it.id }
        }

        fun listToJson(list: List<Source>): String = JSONArray().apply {
            list.forEach { s ->
                put(JSONObject().apply {
                    put("id", s.id)
                    put("kind", nameOf(s.kind))
                    s.url?.let { put("url", it) }
                    s.userId?.let { put("userId", it) }
                    s.userName?.let { put("userName", it) }
                    s.serverId?.let { put("serverId", it) }
                    s.serverName?.let { put("serverName", it) }
                })
            }
        }.toString()

        /** [list] with [source] added at the end, or in place of the entry with its id (a sign-in again). */
        fun withSource(list: List<Source>, source: Source): List<Source> =
            if (list.any { it.id == source.id }) list.map { if (it.id == source.id) source else it } else list + source

        /** [list] with [id] moved by [delta] places (the preferred order), clamped to the ends. */
        fun moved(list: List<Source>, id: String, delta: Int): List<Source> {
            val i = list.indexOfFirst { it.id == id }
            if (i < 0) return list
            val j = (i + delta).coerceIn(0, list.size - 1)
            if (i == j) return list
            return list.toMutableList().apply { add(j, removeAt(i)) }
        }
    }
}
