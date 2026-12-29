package com.kruxsys.klex.downloads

import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.Downloader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** A reply cut short by the server or a proxy must never count as the whole file (B16 of the 2.8.0 audit). */
class WholeFileDownloaderTest {
    private var stored = 0L
    private var serverSize: Long? = null
    private var lengthKnown = false

    /** Media3's downloader: takes one reply of at most [perReply] bytes and calls the file finished. */
    private inner class OneReply(private val fileSize: Long, private val perReply: Long) : Downloader {
        override fun download(progressListener: Downloader.ProgressListener?) {
            if (lengthKnown) return // the stored length says everything is there
            stored = minOf(fileSize, stored + perReply)
            lengthKnown = true
        }

        override fun cancel() = Unit
        override fun remove() = Unit
    }

    private fun downloader(fileSize: Long, perReply: Long, listed: Long) = WholeFileDownloader(
        create = { OneReply(fileSize, perReply) },
        received = { stored },
        expected = { DownloadLength.expected(listed, serverSize) },
        forgetLength = { lengthKnown = false }
    )

    private fun assertCutShort(d: Downloader) = try {
        d.download(null)
        fail("a cut-short file was taken for finished")
    } catch (_: ShortDownloadException) {
    }

    @Test
    fun aCutShortReplyIsAnErrorAndTheNextTryFetchesTheRest() {
        val d = downloader(fileSize = 20, perReply = 8, listed = 20)
        assertCutShort(d)
        assertEquals(8, stored)
        assertCutShort(d)
        assertEquals(16, stored)
        d.download(null)
        assertEquals(20, stored)
    }

    @Test
    fun aServerThatNeverSendsTheRestIsNeverFinished() {
        val d = downloader(fileSize = 8, perReply = 8, listed = 20)
        repeat(6) { assertCutShort(d) }
        assertEquals(8, stored)
    }

    @Test
    fun oneThatAnOlderKlexTookForFinishedIsCompletedOnRetry() {
        stored = 8
        lengthKnown = true
        downloader(fileSize = 20, perReply = 100, listed = 20).download(null)
        assertEquals(20, stored)
    }

    @Test
    fun theServersSizeBeatsAnOutdatedListedOne() {
        serverSize = 12
        downloader(fileSize = 12, perReply = 100, listed = 20).download(null)
        assertEquals(12, stored)
        assertEquals(12L, DownloadLength.expected(20, 12))
        assertEquals(20L, DownloadLength.expected(20, null))
        assertEquals(20L, DownloadLength.expected(20, 0))
        assertNull(DownloadLength.expected(0, null))
    }

    @Test
    fun withoutAnySizeTheReplyIsTheFile() {
        downloader(fileSize = 8, perReply = 8, listed = 0).download(null)
        assertEquals(8, stored)
    }

    /** Pausing or deleting ends a download early; that isn't an error. */
    @Test
    fun aCancelledDownloadIsNotShort() {
        val d = downloader(fileSize = 20, perReply = 8, listed = 20)
        d.cancel()
        d.download(null)
    }

    @Test
    fun theViewerSeesItAsFailedWithRetry() {
        val status = DownloadStatus.of(Download.STATE_COMPLETED, 0, 100f, 0, null, null, short = true)
        assertEquals(DownloadStatus.Failed(DownloadErrors.CUT_SHORT), status)
        assertEquals(DownloadErrors.CUT_SHORT, DownloadErrors.reason(ShortDownloadException(8, 20)))
        assertTrue("Retry" in DownloadErrors.CUT_SHORT)
    }
}
