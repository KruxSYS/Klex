package com.example.plexsync.playback

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.example.plexsync.PlexHttp
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit

/**
 * Preview images for scrubbing, from the file Plex makes when the server's "Generate video preview
 * thumbnails" is on: one BIF per part (`/library/parts/{id}/indexes/sd`), a header, an index of
 * (time, offset) pairs and the JPEGs back to back.
 *
 * The BIF is downloaded once per part into the cache folder (the last few are kept, and Settings >
 * Clear cache empties it) and only its index is held in memory; each image is read from the file when
 * asked for. Files without preview thumbnails simply have none.
 */
class SeekThumbnails(context: Context, private val scope: CoroutineScope) {

    private val dir = File(context.cacheDir, "seek_thumbs")
    private var loadJob: Job? = null

    @Volatile private var bif: Bif? = null

    /** Whether images are ready for the item playing. */
    val isReady: Boolean get() = bif != null

    /** Bumped by every load/clear; a load only publishes its file if it is still the latest. */
    private var generation = 0

    /** Start fetching [meta]'s preview images (in the background), dropping the previous item's. */
    fun load(server: PlexServer, meta: PlexPlaybackMeta) {
        clear()
        val partId = meta.partId ?: return
        if (!meta.hasPreviewThumbs) return
        val gen = synchronized(this) { generation }
        loadJob = scope.launch(Dispatchers.IO) {
            try {
                val file = File(dir, "${server.clientIdentifier}_$partId.bif")
                if (!file.exists()) download(server, partId, file) { !isActive }
                ensureActive()
                file.setLastModified(System.currentTimeMillis())
                prune(keep = file)
                val opened = Bif.open(file)
                // ✅ Cancelling doesn't interrupt the blocking download or open, so a load for the
                // previous item could finish after the next one started: it put the old item's
                // images on the new one and leaked the file it replaced. Only the latest load publishes.
                val published = synchronized(this@SeekThumbnails) {
                    if (gen == generation) { bif?.close(); bif = opened; true } else false
                }
                if (!published) opened.close()
                else Log.i(TAG, "Preview thumbnails ready: ${opened.count} images for part $partId")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                Log.w(TAG, "No preview thumbnails for part $partId: ${t.message}")
            }
        }
    }

    fun clear() {
        loadJob?.cancel()
        loadJob = null
        val old = synchronized(this) {
            generation++
            bif.also { bif = null }
        }
        old?.close()
    }

    /** The image nearest before [positionMs], or null when there are none (yet). */
    suspend fun frameAt(positionMs: Long): Bitmap? {
        val b = bif ?: return null
        return withContext(Dispatchers.IO) { runCatching { b.decode(positionMs) }.getOrNull() }
    }

    private fun download(server: PlexServer, partId: String, target: File, cancelled: () -> Boolean) {
        dir.mkdirs()
        val url = server.baseUrl.trimEnd('/') + "/library/parts/$partId/indexes/sd"
        val req = Request.Builder()
            .url(url)
            .header("X-Plex-Token", server.accessToken)
            .build()
        // A file of its own, so a load for another item can't write to or delete it.
        val tmp = File.createTempFile(target.name, ".part", dir)
        try {
            DOWNLOAD_CLIENT.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                resp.body.byteStream().use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            // Stop downloading for an item that is no longer playing.
                            if (cancelled()) throw kotlinx.coroutines.CancellationException("thumbnails no longer needed")
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            if (!tmp.renameTo(target)) throw IllegalStateException("couldn't save")
        } finally {
            tmp.delete()
        }
    }

    /** Keep the few most recently played files, and drop downloads left over from an earlier run. */
    private fun prune(keep: File) {
        val files = dir.listFiles { f -> f.name.endsWith(".bif") }?.sortedByDescending { it.lastModified() } ?: return
        files.drop(KEEP_FILES).filter { it != keep }.forEach { it.delete() }
        val stale = System.currentTimeMillis() - STALE_PART_MS
        dir.listFiles { f -> f.name.endsWith(".part") && f.lastModified() < stale }?.forEach { it.delete() }
    }

    /** An opened BIF: its index in memory, images read from the file on demand. */
    private class Bif(
        private val raf: RandomAccessFile,
        private val timesMs: LongArray,
        private val offsets: LongArray
    ) : Closeable {
        val count: Int get() = timesMs.size

        @Synchronized
        fun decode(positionMs: Long): Bitmap? {
            if (timesMs.isEmpty()) return null
            // The last image starting at or before the position.
            var lo = 0
            var hi = timesMs.size - 1
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (timesMs[mid] <= positionMs) lo = mid else hi = mid - 1
            }
            val start = offsets[lo]
            val length = (offsets[lo + 1] - start).toInt()
            if (length <= 0 || length > MAX_IMAGE_BYTES) return null
            val bytes = ByteArray(length)
            raf.seek(start)
            raf.readFully(bytes)
            return BitmapFactory.decodeByteArray(bytes, 0, length)
        }

        @Synchronized
        override fun close() = raf.close()

        companion object {
            private val MAGIC = byteArrayOf(0x89.toByte(), 0x42, 0x49, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)

            fun open(file: File): Bif {
                val raf = RandomAccessFile(file, "r")
                try {
                    val header = ByteArray(64)
                    raf.readFully(header)
                    require(header.copyOfRange(0, 8).contentEquals(MAGIC)) { "not a BIF file" }
                    val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                    val count = h.getInt(12)
                    require(count in 1..MAX_IMAGES) { "bad image count $count" }
                    val intervalMs = h.getInt(16).takeIf { it > 0 } ?: 1000

                    // count entries plus the end marker, whose offset is where the last image ends.
                    val index = ByteArray((count + 1) * 8)
                    raf.readFully(index)
                    val ib = ByteBuffer.wrap(index).order(ByteOrder.LITTLE_ENDIAN)
                    val times = LongArray(count)
                    val offsets = LongArray(count + 1)
                    for (i in 0..count) {
                        val t = ib.getInt(i * 8).toLong() and 0xffffffffL
                        offsets[i] = ib.getInt(i * 8 + 4).toLong() and 0xffffffffL
                        if (i < count) times[i] = t * intervalMs
                    }
                    return Bif(raf, times, offsets)
                } catch (t: Throwable) {
                    raf.close()
                    throw t
                }
            }
        }
    }

    private companion object {
        const val TAG = "PlexPlayback"
        const val KEEP_FILES = 5
        const val STALE_PART_MS = 60 * 60 * 1000L
        const val MAX_IMAGES = 100_000
        const val MAX_IMAGE_BYTES = 2 * 1024 * 1024

        /** A 2-hour film's file can be tens of MB: longer timeouts than browsing, same connection pool. */
        val DOWNLOAD_CLIENT by lazy {
            PlexHttp.client.newBuilder()
                .readTimeout(30, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.MINUTES)
                .build()
        }
    }
}
