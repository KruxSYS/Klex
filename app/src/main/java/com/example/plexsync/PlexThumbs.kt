package com.example.plexsync


import java.net.URLEncoder

object PlexThumbs {

    /**
     * Plex thumb paths are usually like "/library/metadata/11920/thumb/1700000000"
     *
     * We should NOT download that raw; use /photo/:/transcode to resize.
     *
     * This endpoint accepts:
     *   /photo/:/transcode?width=..&height=..&minSize=1&upscale=1&url=<ENCODED_PATH>&X-Plex-Token=...
     *
     * url can be a *path* like "/library/metadata/.../thumb/.."
     */
    /** Server-resized artwork of any shape (posters, episode stills, backdrops); null without a path. */
    fun buildImageUrl(serverBaseUrl: String, token: String, path: String?, width: Int, height: Int): String? {
        if (path.isNullOrBlank()) return null
        return buildPosterUrl(serverBaseUrl, token, path, width, height)
    }

    fun buildPosterUrl(
        serverBaseUrl: String,
        token: String,
        thumbPath: String,
        width: Int = 240,
        height: Int = 360
    ): String {
        val base = serverBaseUrl.trimEnd('/')
        // Absolute URLs (cast photos on metadata-static.plex.tv) go through the transcoder as they are.
        val path = if (thumbPath.startsWith("/") || thumbPath.startsWith("http")) thumbPath else "/$thumbPath"
        val enc = URLEncoder.encode(path, "UTF-8")

        return "$base/photo/:/transcode" +
                "?width=$width" +
                "&height=$height" +
                "&minSize=1" +
                "&upscale=1" +
                "&url=$enc" +
                "&X-Plex-Token=$token"
    }
}