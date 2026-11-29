package com.kruxsys.klex.downloads

import java.io.File

/**
 * Download ids, the `klex://` stand-in URIs and the item folders. Pure.
 *
 * ✅ A download's URI is `klex://<serverId><partKey>?download=1`: no host and no token. Media3 keeps that URI
 * in its download index for good, while the server's address changes with the URL race (LAN, remote, relay)
 * and its token with the account. The download data source resolves it per request to the server's current
 * address and sends the current token as a header ([resolve], `KlexDownloads`).
 */
object DownloadUrls {
    const val SCHEME = "klex"
    private const val PREFIX = "$SCHEME://"

    /** A file- and URI-safe id for [ratingKey] on [serverId]; also the Media3 download id and cache key. */
    fun idFor(serverId: String, ratingKey: String): String = "${safe(serverId)}-${safe(ratingKey)}"

    /** How [serverId] appears in a stand-in URI (Plex machine ids are already plain hex). */
    fun serverKey(serverId: String): String = safe(serverId)

    private fun safe(s: String): String = s.map { if (it.isLetterOrDigit() || it == '.' || it == '_') it else '_' }.joinToString("")

    /** The stand-in URI for the original file of [partKey] on [serverId]. */
    fun requestUri(serverId: String, partKey: String): String {
        val path = if (partKey.startsWith("/")) partKey else "/$partKey"
        return PREFIX + safe(serverId) + path + (if ('?' in path) "&" else "?") + "download=1"
    }

    /** The server id a stand-in URI names, or null when it isn't one. */
    fun serverIdOf(uri: String): String? {
        if (!uri.startsWith(PREFIX)) return null
        val rest = uri.substring(PREFIX.length)
        val slash = rest.indexOf('/')
        return (if (slash < 0) rest else rest.substring(0, slash)).takeIf { it.isNotEmpty() }
    }

    /** [uri] (a stand-in) on the server reached at [baseUrl], e.g. https://host:32400/library/parts/…?download=1. */
    fun resolve(uri: String, baseUrl: String): String? {
        val id = serverIdOf(uri) ?: return null
        val path = uri.substring(PREFIX.length + id.length)
        return baseUrl.trimEnd('/') + path
    }

    /** The folder holding a download's record, metadata, poster and subtitles. */
    fun itemDir(root: File, id: String): File = File(File(root, ITEMS_DIR), id)

    /** Where the media cache (Media3 SimpleCache) lives under the downloads root. */
    fun mediaDir(root: File): File = File(root, MEDIA_DIR)

    const val ITEMS_DIR = "items"
    const val MEDIA_DIR = "media"
    const val RECORD_FILE = "record.json"
    const val META_FILE = "meta.xml"
    const val POSTER_FILE = "poster.jpg"
    const val SUBS_DIR = "subs"

    /** A subtitle file's name in `subs/`. */
    fun subtitleFileName(streamId: String, extension: String): String = "${safe(streamId)}.${extension.lowercase()}"
}

/** Choosing the downloads folder. Pure (plain [File]s). */
object DownloadPaths {
    const val DIR_NAME = "downloads"

    /** External app storage is used only with at least this much free. */
    const val MIN_EXTERNAL_FREE = 1_000_000_000L

    /**
     * `getExternalFilesDir(null)/downloads` when that storage is mounted with room, else `filesDir/downloads`.
     * ✅ Never a folder under any of [cacheDirs]: Settings › Clear cache empties the cache folder, and must not
     * take downloads with it. (Neither candidate is under it on Android; this only guards against a change.)
     */
    fun chooseRoot(
        externalFilesDir: File?,
        externalMounted: Boolean,
        externalFreeBytes: Long,
        filesDir: File,
        cacheDirs: List<File>
    ): File {
        val external = externalFilesDir?.takeIf { externalMounted && externalFreeBytes >= MIN_EXTERNAL_FREE }
            ?.let { File(it, DIR_NAME) }
        val candidates = listOfNotNull(external, File(filesDir, DIR_NAME))
        return candidates.firstOrNull { c -> cacheDirs.none { isInside(c, it) } }
            ?: throw IllegalStateException("No download folder outside the cache")
    }

    /** [child] is [parent] or somewhere below it. */
    fun isInside(child: File, parent: File): Boolean {
        val c = child.absoluteFile.normalize().path
        val p = parent.absoluteFile.normalize().path
        return c == p || c.startsWith(p.trimEnd(File.separatorChar) + File.separatorChar)
    }
}

/** Keeping tokens out of what a download stores. Pure. */
object DownloadSecrets {
    private val TOKEN_PARAM = Regex("""(?i)([?&]|&amp;)X-Plex-Token=[^&"'\s<>]*""")

    /** [text] with every `X-Plex-Token=` parameter and every occurrence of [token] removed. */
    fun scrub(text: String, token: String?): String {
        var out = TOKEN_PARAM.replace(text, "")
        if (!token.isNullOrBlank()) out = out.replace(token, "")
        return out
    }

    /** True when [text] still carries [token] or a token parameter. */
    fun containsSecret(text: String, token: String?): Boolean =
        TOKEN_PARAM.containsMatchIn(text) || (!token.isNullOrBlank() && text.contains(token))
}
