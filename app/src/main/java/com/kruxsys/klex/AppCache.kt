package com.kruxsys.klex

import com.kruxsys.klex.jellyfin.JellyfinImages
import android.content.Context
import android.widget.ImageView
import coil.annotation.ExperimentalCoilApi
import coil.dispose
import coil.imageLoader
import coil.load
import coil.transform.RoundedCornersTransformation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The app's caches: saved artwork plus anything else in its cache folder (Settings > Clear cache). */
object AppCache {
    const val IMAGE_DIR = "image_cache"

    /** Bytes used by the cache folder. */
    suspend fun sizeBytes(context: Context): Long = withContext(Dispatchers.IO) {
        context.cacheDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    /**
     * Empties the image caches (memory and disk) and the rest of the cache folder. Sign-in and settings stay.
     * ✅ Downloads stay too: they live under getExternalFilesDir/filesDir (downloads.DownloadPaths refuses any
     * folder inside cacheDir), and this only ever lists cacheDir.
     */
    @OptIn(ExperimentalCoilApi::class) // DiskCache.clear()
    suspend fun clear(context: Context) = withContext(Dispatchers.IO) {
        val loader = context.imageLoader
        loader.memoryCache?.clear()
        loader.diskCache?.clear()
        context.cacheDir.listFiles()?.filter { it.name != IMAGE_DIR }?.forEach { it.deleteRecursively() }
    }
}

/**
 * Plex artwork [path] from [server] at [width]x[height], or nothing without a server or path.
 * ✅ Cached by server, path and size rather than by URL: the URL carries the token and whichever of the
 * server's addresses won the race, so the same poster was downloaded again after a switch or new sign-in.
 */
fun ImageView.loadPlexImage(
    server: PlexServer?,
    path: String?,
    width: Int,
    height: Int,
    cornerRadiusPx: Float = 0f,
    crossfade: Boolean = true
) {
    // Jellyfin / Emby artwork is a `jf:` path, served without auth (no token in the URL); Plex's goes through its transcoder.
    val url = server?.let {
        if (it.isJellyfin) JellyfinImages.url(it.baseUrl, path, width, height)
        else if (it.isEmby) JellyfinImages.url(it.baseUrl, path, width, height, com.kruxsys.klex.jellyfin.MbDialect.EMBY)
        else PlexThumbs.buildImageUrl(it.baseUrl, it.accessToken, path, width, height)
    }
    if (server == null || path == null || url == null) {
        dispose()
        setImageDrawable(null)
        return
    }
    val key = "plex:${server.clientIdentifier}:${width}x$height:$path"
    load(url) {
        crossfade(crossfade)
        diskCacheKey(key)
        // The memory cache holds the finished (rounded) bitmap, so the rounding is part of its key.
        memoryCacheKey(if (cornerRadiusPx > 0f) "$key:r$cornerRadiusPx" else key)
        if (cornerRadiusPx > 0f) transformations(RoundedCornersTransformation(cornerRadiusPx))
    }
}

/** Artwork from an absolute [url] that carries no token (Seerr's TMDB images), or nothing for a blank one. */
fun ImageView.loadUrlImage(url: String?, cornerRadiusPx: Float = 0f, crossfade: Boolean = true) {
    if (url.isNullOrBlank()) {
        dispose()
        setImageDrawable(null)
        return
    }
    load(url) {
        crossfade(crossfade)
        if (cornerRadiusPx > 0f) {
            memoryCacheKey("$url:r$cornerRadiusPx")
            transformations(RoundedCornersTransformation(cornerRadiusPx))
        }
    }
}
