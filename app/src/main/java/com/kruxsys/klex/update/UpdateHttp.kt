package com.kruxsys.klex.update

import android.util.Log
import com.kruxsys.klex.BuildConfig
import com.kruxsys.klex.PlexHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** The server answered the feed or APK request with an error status. */
class UpdateHttpException(val code: Int) : IOException("HTTP $code")

/** The APK grew past its announced size (or the cap): not the file the feed describes. */
class UpdateTooLargeException : IOException("larger than announced")

/**
 * HTTP for the updater. ✅ Requests carry only the Klex User-Agent: no token, client id or account, so the
 * feed learns nothing about who asks. https never redirects to http.
 */
internal object UpdateHttp {
    const val TAG = "KlexUpdate"
    val USER_AGENT = "Klex/${BuildConfig.VERSION_NAME} (Android)"

    /** The feed is tiny. */
    private const val FEED_MAX_BYTES = 64L * 1024

    /** An APK without an announced size is cut off here. */
    const val APK_MAX_BYTES = 200L * 1024 * 1024

    private val feedClient: OkHttpClient by lazy {
        PlexHttp.client.newBuilder().followSslRedirects(false).build()
    }

    /** ✅ No call timeout: PlexHttp's 20 s would end a 20 MB download on a slow link. Reads still time out. */
    private val downloadClient: OkHttpClient by lazy {
        PlexHttp.client.newBuilder()
            .followSslRedirects(false)
            .callTimeout(0, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private fun request(url: String) = Request.Builder()
        .url(url)
        .header("User-Agent", USER_AGENT)
        .header("Cache-Control", "no-cache")
        .build()

    /** GET the feed and parse it. */
    suspend fun fetchFeed(feedUrl: String, allowCleartext: Boolean): UpdateInfo = withContext(Dispatchers.IO) {
        val text = feedClient.newCall(request(feedUrl)).execute().use { r ->
            if (!r.isSuccessful) throw UpdateHttpException(r.code)
            val buf = Buffer()
            val source = r.body.source()
            while (buf.size <= FEED_MAX_BYTES && source.read(buf, 8192) != -1L) Unit
            if (buf.size > FEED_MAX_BYTES) throw UpdateFeedException("The update feed is too large")
            buf.readUtf8()
        }
        UpdateFeed.parse(text, feedUrl, allowCleartext)
    }

    /**
     * Downloads [info]'s APK into [dir] (emptied first) through a `.part` file renamed when complete.
     * [onProgress] gets (bytes so far, total or null) from the IO thread, at most every 200 ms.
     * Cancelling the coroutine cancels the call and deletes the partial file.
     */
    suspend fun download(info: UpdateInfo, dir: File, onProgress: (Long, Long?) -> Unit): File = withContext(Dispatchers.IO) {
        val url = info.url ?: throw IOException("no download address")
        dir.mkdirs()
        dir.listFiles()?.forEach { it.deleteRecursively() }
        val name = "klex-${info.versionCode}.apk"
        val part = File(dir, "$name.part")
        val out = File(dir, name)
        val call = downloadClient.newCall(request(url))
        val cancelHook = currentCoroutineContext().job.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { r ->
                if (!r.isSuccessful) throw UpdateHttpException(r.code)
                val total = info.sizeBytes ?: r.body.contentLength().takeIf { it > 0 }
                val cap = info.sizeBytes ?: APK_MAX_BYTES
                r.body.byteStream().use { input ->
                    part.outputStream().use { o ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var lastReport = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            done += n
                            if (done > cap) throw UpdateTooLargeException()
                            o.write(buf, 0, n)
                            val now = System.nanoTime()
                            if (now - lastReport > 200_000_000L) {
                                lastReport = now
                                onProgress(done, total)
                            }
                        }
                        o.fd.sync()
                        onProgress(done, total)
                    }
                }
            }
            if (!part.renameTo(out)) throw IOException("couldn't save the download")
            out
        } catch (e: Throwable) {
            part.delete()
            out.delete()
            if (e !is CancellationException) Log.w(TAG, "download failed: ${e.javaClass.simpleName}: ${e.message}")
            throw e
        } finally {
            cancelHook.dispose()
        }
    }
}
