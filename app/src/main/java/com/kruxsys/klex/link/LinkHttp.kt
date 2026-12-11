package com.kruxsys.klex.link

import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import kotlin.random.Random

/**
 * Pure helpers for linking a service (Seerr, Tautulli): base-URL clean-up, the phone-link one-time code,
 * the tiny HTTP request parsing [PhoneLinkServer] needs, form decoding, HTML escaping and log redaction.
 * No Android here, so all of it is unit-tested.
 */
object LinkHttp {

    /** No 0/O, 1/I/L: the code is read off a TV and typed on a phone. */
    const val CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
    const val CODE_LENGTH = 6

    /** Largest request (head + body) the phone-link server reads. */
    const val MAX_REQUEST_BYTES = 16 * 1024

    fun newCode(random: Random): String =
        String(CharArray(CODE_LENGTH) { CODE_ALPHABET[random.nextInt(CODE_ALPHABET.length)] })

    /** Constant-time, case-insensitive comparison of the shown code and the one a request carries. */
    fun codeMatches(expected: String, given: String?): Boolean {
        if (given == null) return false
        val a = expected.uppercase(Locale.ROOT).toByteArray()
        val b = given.trim().uppercase(Locale.ROOT).toByteArray()
        return MessageDigest.isEqual(a, b)
    }

    /**
     * A server's base URL as typed: trimmed, `https://` added when there's no scheme, only http(s),
     * a host required, trailing slashes and any of [stripSuffixes] (e.g. "/api/v1") removed.
     * Null when it can't be a URL.
     */
    fun normaliseBaseUrl(raw: String?, stripSuffixes: List<String> = emptyList()): String? {
        var s = raw?.trim().orEmpty()
        if (s.isEmpty() || s.any { it.isWhitespace() }) return null
        val schemeEnd = s.indexOf("://")
        if (schemeEnd < 0) s = "https://$s"
        else {
            val scheme = s.substring(0, schemeEnd).lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return null
            s = scheme + s.substring(schemeEnd)
        }
        // Drop a query or fragment: a base URL has neither.
        s = s.substringBefore('#').substringBefore('?')
        // ✅ Checked before trailing slashes go: "https://" would otherwise shrink to "https:".
        val hostPort = s.substringAfter("://").substringBefore('/')
        if (hostPort.substringBefore(':').let { it.isEmpty() || it.startsWith('.') || it.endsWith('.') }) return null
        var changed = true
        while (changed) {
            changed = false
            while (s.endsWith("/")) { s = s.dropLast(1); changed = true }
            for (suffix in stripSuffixes) {
                if (s.lowercase(Locale.ROOT).endsWith(suffix.lowercase(Locale.ROOT))) {
                    s = s.dropLast(suffix.length); changed = true
                }
            }
        }
        return s
    }

    /** The host (and port) of a base URL, for "Linked as X @ host". */
    fun hostOf(baseUrl: String): String = baseUrl.substringAfter("://").substringBefore('/')

    /** "name @ host" for a linked service ("linked @ host" without a name). */
    fun linkedAs(name: String?, baseUrl: String): String =
        (name?.trim()?.takeIf { it.isNotEmpty() } ?: "linked") + " @ " + hostOf(baseUrl)

    /**
     * Token values in a URL replaced by `***`, for logs: Plex's `X-Plex-Token`, Jellyfin's `ApiKey` /
     * `api_key`, Emby's `api_key` / `X-Emby-Token` / `api-key`, and any `token` / `access_token`.
     */
    fun redactUrl(url: String): String =
        Regex("(?i)([?&](?:apikey|api_key|api-key|x-plex-token|x-emby-token|x-mediabrowser-token|token|access_token)=)[^&#]*")
            .replace(url) { it.groupValues[1] + "***" }

    data class Request(val method: String, val path: String, val query: Map<String, String>)

    /**
     * The request line of an HTTP/1.x request ("GET /link?c=AB12CD HTTP/1.1"). Null when it isn't one;
     * a bad query value is dropped rather than failing the request.
     */
    fun parseRequestLine(line: String?): Request? {
        val parts = line?.trim()?.split(' ') ?: return null
        if (parts.size != 3 || !parts[2].startsWith("HTTP/1.")) return null
        val method = parts[0].uppercase(Locale.ROOT)
        if (method.isEmpty() || !method.all { it in 'A'..'Z' }) return null
        val target = parts[1]
        if (!target.startsWith("/")) return null
        return Request(method, target.substringBefore('?'), parseForm(target.substringAfter('?', "")))
    }

    /** Header name (lower case) → value, from the lines after the request line. */
    fun parseHeaders(lines: List<String>): Map<String, String> = lines.mapNotNull { l ->
        val i = l.indexOf(':')
        if (i <= 0) null else l.substring(0, i).trim().lowercase(Locale.ROOT) to l.substring(i + 1).trim()
    }.toMap()

    /** `application/x-www-form-urlencoded` (or a query string) to a map; the first value of a name wins. */
    fun parseForm(body: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        if (body.isEmpty()) return out
        for (pair in body.split('&')) {
            if (pair.isEmpty()) continue
            val name = decode(pair.substringBefore('=')) ?: continue
            val value = decode(pair.substringAfter('=', "")) ?: continue
            if (name.isNotEmpty() && name !in out) out[name] = value
        }
        return out
    }

    private fun decode(s: String): String? = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrNull()

    fun htmlEscape(s: String): String = buildString(s.length) {
        for (c in s) when (c) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(c)
        }
    }
}
