package com.kruxsys.klex.jellyfin

import java.net.URLEncoder

/**
 * The two servers of the MediaBrowser family Klex speaks to: Jellyfin and Emby. Their JSON is the same
 * (one parser, [JellyfinParser]; one playback decision, [JellyfinDecision]); the routes, the base path and
 * the auth headers differ. Checked with `service/test/jellyfin/probe.mjs` (Jellyfin 10.10/10.11/12.x) and
 * `service/test/emby/probe.mjs` (Emby 4.9.5.0 / 4.10.3.0).
 *
 * [userId] arguments are already URL-encoded.
 */
enum class MbDialect(
    /** The product name used in messages ("Jellyfin", "Emby"). */
    val product: String,
    /** Prefix of the [com.kruxsys.klex.PlexServer.clientIdentifier] (and the room scope): `jf:` / `emby:`. */
    val idPrefix: String,
    /** Where the API lives under the address the user typed: Emby's canonical `/emby`. */
    val basePath: String
) {
    JELLYFIN("Jellyfin", "jf:", ""),
    EMBY("Emby", "emby:", "/emby");

    /** A full URL for an API [path] (starting with `/`) on [baseUrl]. */
    fun url(baseUrl: String, path: String): String = baseUrl.trimEnd('/') + basePath + path

    /**
     * The request headers carrying who Klex is and the token. Jellyfin: the one
     * `Authorization: MediaBrowser …, Token="…"` header (12.x refuses `X-Emby-*`). Emby: its own
     * `X-Emby-Authorization: Emby …` plus `X-Emby-Token`. Never a token in a URL.
     */
    fun headers(client: JellyfinClient, token: String?): List<Pair<String, String>> = when (this) {
        JELLYFIN -> listOf("Authorization" to client.header(token))
        EMBY -> buildList {
            add("X-Emby-Authorization" to EmbyAuthHeader.build(client.device, client.deviceId, client.version))
            if (!token.isNullOrBlank()) add("X-Emby-Token" to token)
        }
    }

    // ------------------------------------------------------------------ routes

    /** The user's libraries. */
    fun views(userId: String): String = when (this) {
        JELLYFIN -> "/UserViews?userId=$userId"
        EMBY -> "/Users/$userId/Views?UserId=$userId"
    }

    /** The item query; callers append `&…` parameters. */
    fun items(userId: String): String = when (this) {
        JELLYFIN -> "/Items?userId=$userId"
        EMBY -> "/Users/$userId/Items?UserId=$userId"
    }

    /** One item (with the user's data); callers may append `&Fields=…`. */
    fun item(userId: String, itemId: String): String = when (this) {
        JELLYFIN -> "/Items/$itemId?userId=$userId"
        EMBY -> "/Users/$userId/Items/$itemId?UserId=$userId"
    }

    /** Continue Watching; callers append `&…`. */
    fun resume(userId: String): String = when (this) {
        JELLYFIN -> "/UserItems/Resume?userId=$userId"
        EMBY -> "/Users/$userId/Items/Resume?UserId=$userId&Recursive=true"
    }

    /** The newest titles of a library (a bare array); callers append `&…`. */
    fun latest(userId: String): String = when (this) {
        JELLYFIN -> "/Items/Latest?userId=$userId"
        EMBY -> "/Users/$userId/Items/Latest?UserId=$userId"
    }

    /** Next Up; callers append `&…`. ✅ Emby 4.10's default Next Up stays empty; the legacy one is right. */
    fun nextUp(userId: String): String = when (this) {
        JELLYFIN -> "/Shows/NextUp?userId=$userId"
        EMBY -> "/Shows/NextUp?UserId=$userId&LegacyNextUp=true"
    }

    /** Mark watched (POST) / unwatched (DELETE). */
    fun played(userId: String, itemId: String): String = when (this) {
        JELLYFIN -> "/UserPlayedItems/$itemId?userId=$userId"
        EMBY -> "/Users/$userId/PlayedItems/$itemId"
    }

    /** A text subtitle as srt or vtt (Jellyfin's route has a start-position segment, Emby's not). */
    fun subtitlePath(itemId: String, sourceId: String, index: Int, ext: String): String = when (this) {
        JELLYFIN -> "/Videos/$itemId/$sourceId/Subtitles/$index/0/Stream.$ext"
        EMBY -> "/Videos/$itemId/$sourceId/Subtitles/$index/Stream.$ext"
    }

    /** Resize parameters of `/Items/{id}/Images/{type}` (Emby has no `fillWidth`). */
    fun imageSize(width: Int, height: Int): String = when (this) {
        JELLYFIN -> "fillWidth=$width&fillHeight=$height"
        EMBY -> "maxWidth=$width&maxHeight=$height"
    }

    /** A server's [com.kruxsys.klex.PlexServer.clientIdentifier] from its `Id`. */
    fun serverKey(serverId: String): String = idPrefix + serverId

    companion object {
        fun forServerKey(key: String?): MbDialect? = entries.firstOrNull { key?.startsWith(it.idPrefix) == true }
    }
}

/**
 * Emby's `X-Emby-Authorization: Emby Client="Klex", Device="…", DeviceId="…", Version="…"` (the token goes
 * in `X-Emby-Token`). Values are URL-encoded like Jellyfin's header, so a quote or comma can't break it.
 */
object EmbyAuthHeader {
    fun build(device: String, deviceId: String, version: String): String = buildString {
        append("Emby ")
        append("Client=\"").append(enc(JellyfinAuthHeader.CLIENT)).append('"')
        append(", Device=\"").append(enc(device.ifBlank { "Android" })).append('"')
        append(", DeviceId=\"").append(enc(deviceId)).append('"')
        append(", Version=\"").append(enc(version)).append('"')
    }

    private fun enc(v: String): String = URLEncoder.encode(v, "UTF-8").replace("+", "%20")
}
