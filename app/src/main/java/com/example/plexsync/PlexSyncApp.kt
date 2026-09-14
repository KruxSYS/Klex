package com.example.plexsync

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache

/** The app: owns the image loader every screen shares. */
class PlexSyncApp : Application(), ImageLoaderFactory {

    /**
     * Artwork is kept in memory and on disk (Settings > Image cache size, applied when the app starts).
     * ✅ Plex's caching headers are ignored: when artwork changes, its path changes too (/thumb/<timestamp>),
     * so a cached image can't go stale; honouring the headers left posters downloading again every visit.
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient { PlexHttp.client }
        .memoryCache { MemoryCache.Builder(this).maxSizePercent(0.20).build() }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve(AppCache.IMAGE_DIR))
                .maxSizeBytes(AppPrefs(this).imageCacheMb * 1024L * 1024L)
                .build()
        }
        .respectCacheHeaders(false)
        .build()
}
