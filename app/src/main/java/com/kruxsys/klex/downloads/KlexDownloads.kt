package com.kruxsys.klex.downloads

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.NotificationUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Requirements
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.AuthActivity
import com.kruxsys.klex.PlexClientId
import com.kruxsys.klex.R
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors

/** A finished download as the player takes it: the stand-in URI, its cache key and its subtitle files. */
data class LocalSource(
    val id: String,
    val uri: Uri,
    /** Plex subtitle stream id → the saved srt/vtt. */
    val subtitles: Map<String, File>
)

/**
 * The download engine, one per process: Media3's [DownloadManager] over a [SimpleCache] that never evicts, the
 * download records ([DownloadStore]) and the notifications. [KlexDownloadService] and the screens share it.
 *
 * ✅ The files live under the downloads root (DownloadPaths: external app storage or filesDir), never in cacheDir,
 * so Settings › Clear cache (AppCache.clear, which only lists cacheDir) leaves them alone.
 * ✅ Nothing stored carries the Plex token: requests use `klex://` URIs that [resolve] turns into the server's
 * current address, with the current per-server token sent as an `X-Plex-Token` header.
 */
@OptIn(UnstableApi::class)
class KlexDownloads private constructor(context: Context, val root: File, val rootIsFallback: Boolean) {
    private val appContext = context.applicationContext
    private val prefs = AppPrefs(appContext)
    val store = DownloadStore(root)
    private val database = StandaloneDatabaseProvider(appContext)
    val cache = SimpleCache(DownloadUrls.mediaDir(root), NoOpCacheEvictor(), database)
    val notifications = DownloadNotificationHelper(appContext, CHANNEL_ID)
    val manager: DownloadManager
    private val main = Handler(Looper.getMainLooper())

    /** Called (on main) whenever a download or record changes. */
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    /** Every download Media3 knows, including finished and failed ones (the manager only lists unfinished). */
    private val known = HashMap<String, Download>()

    /** Last progress sample per download, for the speed. */
    private val samples = HashMap<String, Triple<Long, Long, Long?>>()

    /** Each file's size as its server last gave it (download threads). */
    private val serverSizes = ConcurrentHashMap<String, Long>()

    /** Set by the app: fetches a finished download's missing poster or subtitles. */
    var onCompleted: ((DownloadRecord) -> Unit)? = null

    init {
        val clientId = PlexClientId.get(appContext)
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setDefaultRequestProperties(
                mapOf(
                    "X-Plex-Client-Identifier" to clientId,
                    "X-Plex-Product" to "Klex",
                    "X-Plex-Version" to "1.0",
                    "X-Plex-Platform" to "Android",
                    "X-Plex-Platform-Version" to (Build.VERSION.RELEASE ?: "0"),
                    "X-Plex-Device" to "AndroidTV",
                    "X-Plex-Model" to (Build.MODEL ?: "AndroidTV"),
                    "X-Plex-Device-Name" to (Build.MODEL ?: "AndroidTV")
                )
            )
        val upstream = ResolvingDataSource.Factory(http) { spec ->
            val uri = spec.uri.toString()
            val key = DownloadUrls.serverIdOf(uri) ?: return@Factory spec
            val server = DownloadServers.require(appContext, key)
            if (server.accessToken.isBlank()) throw DownloadAuthException(DownloadErrors.SIGN_IN)
            val resolved = DownloadUrls.resolve(uri, server.baseUrl) ?: throw DownloadAuthException(DownloadErrors.SIGN_IN)
            // The token travels only in this request's header; the URI Media3 stores stays klex://.
            spec.withUri(Uri.parse(resolved)).withAdditionalHeaders(mapOf("X-Plex-Token" to server.accessToken))
        }
        val sizes = DataSource.Factory { FileSizeNotingSource(upstream.createDataSource()) { id, size -> serverSizes[id] = size } }
        val toCache = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(sizes)
        val downloaders = DefaultDownloaderFactory(toCache, Executors.newFixedThreadPool(3))
        manager = DownloadManager(appContext, DefaultDownloadIndex(database)) { request ->
            val key = request.id // also the cache key
            WholeFileDownloader(
                create = { downloaders.createDownloader(request) },
                received = { cache.getCachedBytes(key, 0, C.LENGTH_UNSET.toLong()) },
                expected = { DownloadLength.expected(store.get(key)?.sizeBytes ?: 0L, serverSizes[key]) },
                forgetLength = {
                    cache.applyContentMetadataMutations(key, ContentMetadataMutations().remove(ContentMetadata.KEY_CONTENT_LENGTH))
                }
            )
        }
        manager.maxParallelDownloads = prefs.downloadParallel
        manager.requirements = requirements(prefs)
        loadKnown()
        manager.addListener(object : DownloadManager.Listener {
            override fun onDownloadChanged(downloadManager: DownloadManager, download: Download, finalException: Exception?) =
                onChanged(download, finalException)

            override fun onDownloadRemoved(downloadManager: DownloadManager, download: Download) {
                known.remove(download.request.id)
                notifyChanged()
            }

            override fun onRequirementsStateChanged(downloadManager: DownloadManager, requirements: Requirements, notMetRequirements: Int) =
                notifyChanged()

            override fun onInitialized(downloadManager: DownloadManager) = notifyChanged()
        })
    }

    private fun loadKnown() {
        try {
            manager.downloadIndex.getDownloads().use { c ->
                while (c.moveToNext()) known[c.download.request.id] = c.download
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Couldn't read the download index", t)
        }
    }

    private fun onChanged(download: Download, error: Exception?) {
        val id = download.request.id
        val before = known[id]?.state
        known[id] = download
        when (download.state) {
            Download.STATE_FAILED -> {
                val reason = DownloadErrors.reason(error)
                Log.w(TAG, "Download $id failed: $reason (${error?.javaClass?.simpleName})")
                val r = store.update(id) { it.copy(failure = reason) }
                if (before != Download.STATE_FAILED && r != null) {
                    notifyDone(r, appContext.getString(R.string.download_failed_note, DownloadFormat.displayTitle(r), reason), failed = true)
                }
            }
            Download.STATE_COMPLETED -> {
                val r = store.update(id) { r ->
                    val size = download.bytesDownloaded // checked against the server (WholeFileDownloader)
                    if (!r.counted) prefs.downloadedBytesTotal = prefs.downloadedBytesTotal + size
                    r.copy(counted = true, failure = null, sizeBytes = size)
                }
                if (before != Download.STATE_COMPLETED && r != null) {
                    notifyDone(r, DownloadFormat.displayTitle(r), failed = false)
                    onCompleted?.invoke(r)
                }
            }
            Download.STATE_QUEUED, Download.STATE_DOWNLOADING, Download.STATE_RESTARTING ->
                if (store.get(id)?.failure != null) store.update(id) { it.copy(failure = null) }
            else -> Unit // stopped (paused) or being removed: nothing to record
        }
        notifyChanged()
    }

    private fun notifyDone(r: DownloadRecord, text: String, failed: Boolean) {
        val n = if (failed) notifications.buildDownloadFailedNotification(appContext, R.drawable.ic_download, contentIntent(appContext), text)
        else notifications.buildDownloadCompletedNotification(appContext, R.drawable.ic_download, contentIntent(appContext), text)
        // NotificationUtil does nothing harmful without the permission (Android 13+ just drops it).
        runCatching { NotificationUtil.setNotification(appContext, DONE_NOTIFICATION_BASE + (r.id.hashCode() and 0xFFFF), n) }
    }

    // ------------------- listeners -------------------

    fun addListener(l: () -> Unit) {
        listeners += l
    }

    fun removeListener(l: () -> Unit) {
        listeners -= l
    }

    fun notifyChanged() {
        if (Looper.myLooper() == Looper.getMainLooper()) listeners.forEach { it() } else main.post { listeners.forEach { it() } }
    }

    // ------------------- reading -------------------

    /** The Media3 download for [id], live progress included. */
    private fun download(id: String): Download? =
        manager.currentDownloads.firstOrNull { it.request.id == id } ?: known[id]

    /** Every download with where it stands. Main thread. */
    @MainThread
    fun entries(): List<DownloadEntry> {
        val current = manager.currentDownloads.associateBy { it.request.id }
        val notMet = manager.notMetRequirements
        val now = SystemClock.elapsedRealtime()
        return store.all().map { r ->
            val d = current[r.id] ?: known[r.id]
            val speed = d?.takeIf { it.state == Download.STATE_DOWNLOADING }?.let { speedOf(r.id, it.bytesDownloaded, now) }
            val status = if (d == null) DownloadStatus.of(DownloadStatus.STATE_MISSING, 0, -1f, 0, null, r.failure)
            else DownloadStatus.of(d.state, d.stopReason, d.percentDownloaded, notMet, speed, r.failure, isShort(d, r))
            DownloadEntry(r, status, d?.bytesDownloaded ?: 0L)
        }
    }

    /** Finished by a Klex before 2.8 with part of the file missing. */
    private fun isShort(d: Download, r: DownloadRecord) = d.state == Download.STATE_COMPLETED && d.bytesDownloaded < r.sizeBytes

    private fun speedOf(id: String, bytes: Long, now: Long): Long? {
        val last = samples[id]
        if (last == null || bytes < last.first) {
            samples[id] = Triple(bytes, now, null)
            return null
        }
        val dt = now - last.second
        if (dt < 900) return last.third
        val bps = ((bytes - last.first) * 1000L / dt).coerceAtLeast(0L)
        samples[id] = Triple(bytes, now, bps)
        return bps
    }

    fun entry(id: String): DownloadEntry? = entries().firstOrNull { it.id == id }

    fun idFor(serverId: String, ratingKey: String) = DownloadUrls.idFor(serverId, ratingKey)

    fun statusOf(serverId: String, ratingKey: String): DownloadStatus? = entry(idFor(serverId, ratingKey))?.status

    /** Every download from [serverId] by rating key, with where it stands (one pass, for a page of episodes). */
    fun statusesFor(serverId: String): Map<String, DownloadStatus> =
        entries().filter { it.record.serverId == serverId }.associate { it.record.ratingKey to it.status }

    /**
     * The local copy of [ratingKey] on [serverId] when it is fully downloaded and still the same file as
     * Plex's current part ([partId]; null = don't check, e.g. offline).
     */
    fun localSource(serverId: String, ratingKey: String, partId: String?): LocalSource? {
        val id = idFor(serverId, ratingKey)
        val r = store.get(id) ?: return null
        val d = download(id) ?: return null
        if (d.state != Download.STATE_COMPLETED || isShort(d, r)) return null
        if (partId != null && partId != r.partId) return null
        val dir = File(store.itemDir(id), DownloadUrls.SUBS_DIR)
        val subs = r.subtitles.mapNotNull { s -> File(dir, s.file).takeIf { it.isFile }?.let { s.streamId to it } }.toMap()
        return LocalSource(id, Uri.parse(DownloadUrls.requestUri(r.serverId, r.partKey)), subs)
    }

    /** Bytes free on the downloads volume. */
    fun freeBytes(): Long = runCatching { StatFs(root.path).availableBytes }.getOrDefault(0L)

    // ------------------- changing -------------------

    /** Queues [record]'s file (its record and extras are already saved). */
    fun start(record: DownloadRecord) {
        val request = DownloadRequest.Builder(record.id, Uri.parse(DownloadUrls.requestUri(record.serverId, record.partKey)))
            .setCustomCacheKey(record.id)
            .build()
        DownloadService.sendAddDownload(appContext, KlexDownloadService::class.java, request, false)
    }

    fun pause(id: String) =
        DownloadService.sendSetStopReason(appContext, KlexDownloadService::class.java, id, DownloadStatus.STOP_REASON_PAUSED, false)

    fun resume(id: String) =
        DownloadService.sendSetStopReason(appContext, KlexDownloadService::class.java, id, Download.STOP_REASON_NONE, false)

    /** A failed (or lost) download starts again from what it already has. */
    fun retry(id: String) {
        val r = store.update(id) { it.copy(failure = null) } ?: return
        start(r)
        notifyChanged()
    }

    /** Deletes downloads: the media (Media3) and the record folder. */
    fun delete(ids: Collection<String>) {
        for (id in ids) {
            DownloadService.sendRemoveDownload(appContext, KlexDownloadService::class.java, id, false)
            store.delete(id)
            samples.remove(id)
        }
        notifyChanged()
    }

    fun deleteAll() {
        DownloadService.sendRemoveAllDownloads(appContext, KlexDownloadService::class.java, false)
        for (r in store.all()) store.delete(r.id)
        samples.clear()
        notifyChanged()
    }

    /** Settings › Downloads changed: parallel downloads and the network rule. */
    fun applySettings() {
        manager.maxParallelDownloads = prefs.downloadParallel
        DownloadService.sendSetRequirements(appContext, KlexDownloadService::class.java, requirements(prefs), false)
        notifyChanged()
    }

    /** Starts the service when something is still to download (after an app restart). */
    fun resumePending() {
        val pending = known.values.any { it.state == Download.STATE_QUEUED || it.state == Download.STATE_DOWNLOADING || it.state == Download.STATE_RESTARTING }
        if (pending) runCatching { DownloadService.start(appContext, KlexDownloadService::class.java) }
            .onFailure { Log.w(TAG, "Couldn't start the download service", it) }
    }

    /**
     * For playing a finished download: reads the media from the download cache only (nothing is fetched or
     * written; a missing range fails), and `file://` subtitles through [DefaultDataSource].
     */
    fun readOnlyDataSourceFactory(context: Context): DataSource.Factory = CacheDataSource.Factory()
        .setCache(cache)
        .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context.applicationContext))
        .setCacheWriteDataSinkFactory(null)

    companion object {
        private const val TAG = "PlexDownloads"
        const val CHANNEL_ID = "downloads"
        const val FOREGROUND_NOTIFICATION_ID = 4201
        private const val DONE_NOTIFICATION_BASE = 0x420000

        @Volatile
        private var instance: KlexDownloads? = null

        /** The engine (created on first use, on the main thread). */
        @MainThread
        fun get(context: Context): KlexDownloads {
            instance?.let { return it }
            synchronized(this) {
                instance?.let { return it }
                val app = context.applicationContext
                val (root, fallback) = rootFor(app)
                return KlexDownloads(app, root, fallback).also { instance = it }
            }
        }

        /** The engine if it's already running (never creates it). */
        fun peek(): KlexDownloads? = instance

        fun requirements(prefs: AppPrefs): Requirements =
            Requirements(if (prefs.downloadUnmeteredOnly) Requirements.NETWORK_UNMETERED else Requirements.NETWORK)

        /** The saved downloads folder, else a new choice (saved). A saved one that's gone is used again next start. */
        private fun rootFor(context: Context): Pair<File, Boolean> {
            val prefs = AppPrefs(context)
            prefs.downloadRoot?.let { saved ->
                val f = File(saved)
                if (f.isDirectory || f.mkdirs()) return f to false
                Log.w(TAG, "Saved download folder is unavailable; using app storage for now")
                return File(context.filesDir, DownloadPaths.DIR_NAME).apply { mkdirs() } to true
            }
            val external = context.getExternalFilesDir(null)
            val mounted = external != null && Environment.getExternalStorageState(external) == Environment.MEDIA_MOUNTED
            val free = if (mounted) runCatching { StatFs(external!!.path).availableBytes }.getOrDefault(0L) else 0L
            val root = DownloadPaths.chooseRoot(
                external, mounted, free, context.filesDir,
                listOfNotNull(context.cacheDir, context.externalCacheDir, context.codeCacheDir)
            )
            root.mkdirs()
            prefs.downloadRoot = root.absolutePath
            return root to false
        }

        fun contentIntent(context: Context): PendingIntent = PendingIntent.getActivity(
            context, 0,
            Intent(context, AuthActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
