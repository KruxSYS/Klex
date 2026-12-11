package com.kruxsys.klex

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache

/** The app: owns the image loader every screen shares. */
class KlexApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        // 2.1.1: a blank or legacy sync address stored by an older build would hide the build default.
        // 2.7.0: the 2.6.x sign-in becomes the first source (once), before anything reads the sources.
        AppPrefs(this).migrateSources()
        AppPrefs(this).migrateSyncServerUrl()
    }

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
