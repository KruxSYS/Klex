package com.kruxsys.klex.jellyfin

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * The one auth form every supported Jellyfin accepts (10.10, 10.11 and 12.x, which turns the legacy
 * `X-Emby-*` headers and `api_key` off):
 * `Authorization: MediaBrowser Client="Klex", Device="…", DeviceId="…", Version="…"[, Token="…"]`.
 * Values are URL-encoded, as Jellyfin's own clients do, so a quote or comma in a device name can't break
 * the header.
 */
object JellyfinAuthHeader {
    const val CLIENT = "Klex"

    fun build(device: String, deviceId: String, version: String, token: String? = null): String = buildString {
        append("MediaBrowser ")
        append("Client=\"").append(enc(CLIENT)).append('"')
        append(", Device=\"").append(enc(device.ifBlank { "Android" })).append('"')
        append(", DeviceId=\"").append(enc(deviceId)).append('"')
        append(", Version=\"").append(enc(version)).append('"')
        if (!token.isNullOrBlank()) append(", Token=\"").append(enc(token)).append('"')
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}

/** What the user types as the server address, made into a base URL. */
object JellyfinUrl {
    const val DEFAULT_PORT = 8096

    /**
     * `host`, `host:port`, `http(s)://host[:port][/path]`, or a URL copied from the web UI
     * (`…/web/#/home`): the base URL without a trailing slash, or null when it isn't an address.
     * With no scheme, `http://` and (with no port either) Jellyfin's default 8096.
     */
    fun normalise(input: String?): String? {
        var s = input?.trim().orEmpty()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        val hadScheme = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(s)
        if (!hadScheme) s = "http://$s"
        val uri = runCatching { URI(s) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host ?: return null
        if (uri.rawUserInfo != null) return null
        val port = when {
            uri.port > 0 -> uri.port
            !hadScheme -> DEFAULT_PORT
            else -> -1
        }
        var path = uri.rawPath.orEmpty().trimEnd('/')
        // The web UI's own pages are under /web; the API is beside it.
        path = path.replace(Regex("(?i)/web(/index\\.html)?$"), "")
        val hostPart = if (host.contains(':') && !host.startsWith("[")) "[$host]" else host
        return buildString {
            append(scheme).append("://").append(hostPart)
            if (port > 0) append(':').append(port)
            append(path)
        }
    }

    /** The server's Quick Connect page in its web UI (for the QR code). */
    fun quickConnectPage(baseUrl: String): String = "${baseUrl.trimEnd('/')}/web/#/quickconnect"
}

/** Jellyfin versions Klex works with: 10.10.0 and later (10.11, 12.x). */
object JellyfinVersion {
    val MINIMUM = listOf(10, 10, 0)
    const val MINIMUM_LABEL = "10.10"

    /** "10.11.11" → [10, 11, 11]; null when it isn't a version. */
    fun parse(version: String?): List<Int>? {
        val parts = version?.trim()?.split('.')?.takeIf { it.size >= 2 } ?: return null
        val nums = parts.take(3).map { p -> p.takeWhile(Char::isDigit).toIntOrNull() ?: return null }
        return nums + List(3 - nums.size) { 0 }
    }

    fun isSupported(version: String?): Boolean {
        val v = parse(version) ?: return false
        for (i in 0 until 3) {
            if (v[i] != MINIMUM[i]) return v[i] > MINIMUM[i]
        }
        return true
    }

    /** Why a server can't be used, in plain words, or null when it can. */
    fun problem(version: String?): String? = when {
        parse(version) == null -> "This doesn't look like a Jellyfin server."
        !isSupported(version) -> "Jellyfin $version is too old. Klex needs Jellyfin $MINIMUM_LABEL or later."
        else -> null
    }
}

/** Jellyfin counts time in ticks of 100 ns. */
object JellyfinTicks {
    const val PER_MS = 10_000L

    fun toMs(ticks: Long?): Long? = ticks?.let { it / PER_MS }
    fun fromMs(ms: Long): Long = ms.coerceAtLeast(0L) * PER_MS
}

/**
 * Artwork. A Jellyfin item's image is carried in the Plex models' `thumb` / `art` fields as
 * `jf:<itemId>:<Primary|Backdrop|Thumb>:<tag>`, and only turned into a URL when loaded. Jellyfin serves
 * images without auth, so the URL never carries a token; the cache key is server id + path + size.
 * Emby items use the same `jf:` paths (the server's kind picks the URL form: [MbDialect.imageSize]).
 */
object JellyfinImages {
    private const val PREFIX = "jf:"

    fun path(itemId: String?, type: String, tag: String?): String? =
        if (itemId.isNullOrBlank() || tag.isNullOrBlank()) null else "$PREFIX$itemId:$type:$tag"

    fun isPath(path: String?): Boolean = path?.startsWith(PREFIX) == true

    /** The resized image for a [path] from [path], or null when it isn't one. */
    fun url(baseUrl: String, path: String?, width: Int, height: Int, dialect: MbDialect = MbDialect.JELLYFIN): String? {
        if (!isPath(path)) return null
        val parts = path!!.removePrefix(PREFIX).split(':')
        if (parts.size != 3 || parts.any { it.isBlank() }) return null
        val (id, type, tag) = parts
        return dialect.url(baseUrl, "/Items/$id/Images/$type?tag=$tag&${dialect.imageSize(width, height)}&quality=90")
    }
}
