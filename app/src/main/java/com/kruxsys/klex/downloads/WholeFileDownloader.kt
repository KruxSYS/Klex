package com.kruxsys.klex.downloads

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.HttpUtil
import androidx.media3.exoplayer.offline.Downloader
import java.io.IOException

/** The server ended its reply before the end of the file. What arrived is kept; the next try carries on after it. */
class ShortDownloadException(received: Long, expected: Long) : IOException("Got $received of $expected bytes")

/** How long a downloaded file should be. Pure. */
object DownloadLength {
    /**
     * [serverTotal] (from a `Content-Range` reply) is the file as it is now; [listedSize] is what the library says
     * (0 = nothing), which can be out of date. Null when neither is known: then any length has to do.
     */
    fun expected(listedSize: Long, serverTotal: Long?): Long? = serverTotal?.takeIf { it > 0 } ?: listedSize.takeIf { it > 0 }
}

/**
 * ✅ Media3 takes the end of a reply for the end of the file: a reply cut short by the server or a proxy was stored
 * with its own length as the full one, listed as Downloaded and stopped partway when played. This checks the length
 * before Media3 records the download as finished. A short one is an [IOException], so Media3's own retries fetch the
 * rest, and without any progress the download ends as Failed.
 *
 * @param create a new download of the same file (Media3's keeps its place in 32 bits, which a big file overflows).
 * @param received bytes stored so far; Media3's own count of a finished block can't be used for the same reason.
 * @param expected the whole file's size ([DownloadLength.expected]); null = not known, nothing to compare.
 * @param forgetLength drops the stored (wrong) length, so the next try asks for everything after what is there.
 */
@OptIn(UnstableApi::class)
class WholeFileDownloader(
    private val create: () -> Downloader,
    private val received: () -> Long,
    private val expected: () -> Long?,
    private val forgetLength: () -> Unit
) : Downloader {
    @Volatile private var current: Downloader? = null
    @Volatile private var cancelled = false

    override fun download(progressListener: Downloader.ProgressListener?) {
        // One an older Klex took for finished: its stored length would end this try before it starts.
        if (received() > 0 && isShort()) forgetLength()
        val d = create()
        current = d
        if (cancelled) return
        d.download(progressListener)
        if (cancelled || !isShort()) return
        val got = received()
        forgetLength()
        throw ShortDownloadException(got, expected() ?: 0L)
    }

    private fun isShort(): Boolean = received() < (expected() ?: 0L)

    override fun cancel() {
        cancelled = true
        current?.cancel()
    }

    override fun remove() = create().remove()
}

/**
 * Tells [note] the full size of a file whenever the server gives it away, by the request's cache key: in a
 * `Content-Range`, or by having nothing after what is already stored (416, which Plex sends without a size).
 */
@OptIn(UnstableApi::class)
class FileSizeNotingSource(private val source: DataSource, private val note: (key: String, size: Long) -> Unit) : DataSource by source {
    private var nothingLeft = false

    override fun open(dataSpec: DataSpec): Long {
        nothingLeft = false
        val key = dataSpec.key ?: return source.open(dataSpec)
        val length = try {
            source.open(dataSpec)
        } catch (e: HttpDataSource.InvalidResponseCodeException) {
            if (e.responseCode != 416 || dataSpec.position == 0L || dataSpec.length != C.LENGTH_UNSET.toLong()) throw e
            nothingLeft = true
            note(key, dataSpec.position)
            return 0
        }
        val range = responseHeaders.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull()
        val size = HttpUtil.getDocumentSize(range)
        if (size != C.LENGTH_UNSET.toLong()) note(key, size)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        if (nothingLeft) C.RESULT_END_OF_INPUT else source.read(buffer, offset, length)

    // A default method of the Java interface, which `by` leaves out.
    override fun getResponseHeaders(): Map<String, List<String>> = source.responseHeaders
}
