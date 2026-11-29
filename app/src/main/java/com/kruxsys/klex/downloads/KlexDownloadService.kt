package com.kruxsys.klex.downloads

import android.app.Notification
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.PlatformScheduler
import androidx.media3.exoplayer.scheduler.Scheduler
import com.kruxsys.klex.R

/**
 * Runs downloads in the foreground (type dataSync) with a progress notification. The JobScheduler restarts it
 * when the network requirement is met again while the app isn't running.
 */
@OptIn(UnstableApi::class)
class KlexDownloadService : DownloadService(
    KlexDownloads.FOREGROUND_NOTIFICATION_ID,
    DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL,
    KlexDownloads.CHANNEL_ID,
    R.string.download_channel_name,
    R.string.download_channel_description
) {
    override fun getDownloadManager(): DownloadManager = KlexDownloads.get(this).manager

    override fun getScheduler(): Scheduler = PlatformScheduler(this, JOB_ID)

    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification {
        val engine = KlexDownloads.get(this)
        val running = downloads.filter { it.state == Download.STATE_DOWNLOADING }
        val message = when {
            running.size == 1 -> engine.store.get(running[0].request.id)?.let(DownloadFormat::displayTitle)
            running.size > 1 -> DownloadFormat.count(running.size, "download") + " running"
            else -> DownloadStatus.waitingReason(notMetRequirements)
        }
        return engine.notifications.buildProgressNotification(
            this, R.drawable.ic_download, KlexDownloads.contentIntent(this), message, downloads, notMetRequirements
        )
    }

    private companion object {
        const val JOB_ID = 4201
    }
}
