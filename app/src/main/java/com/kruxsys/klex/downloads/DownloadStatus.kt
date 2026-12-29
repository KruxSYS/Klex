package com.kruxsys.klex.downloads

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.scheduler.Requirements

/** Where a download stands, in the terms the screens use. Pure. */
sealed interface DownloadStatus {
    data object Queued : DownloadStatus
    /** Queued, but held by a requirement (no network, or not Wi-Fi/Ethernet while that's required). */
    data class Waiting(val reason: String) : DownloadStatus
    data class Downloading(val percent: Float?, val bytesPerSec: Long?) : DownloadStatus
    data class Paused(val percent: Float?) : DownloadStatus
    data class Failed(val reason: String) : DownloadStatus
    data object Done : DownloadStatus
    data object Removing : DownloadStatus

    /** Still to finish: queued, waiting, downloading or paused. */
    val isUnfinished: Boolean get() = this is Queued || this is Waiting || this is Downloading || this is Paused

    val isActive: Boolean get() = this is Queued || this is Waiting || this is Downloading

    @OptIn(UnstableApi::class)
    companion object {
        /** The stop reason Klex uses for a download the viewer paused. */
        const val STOP_REASON_PAUSED = 1

        /** No Media3 download for a record (it was lost, e.g. after storage trouble): shown as failed. */
        const val STATE_MISSING = -1

        /**
         * From Media3's [Download] state, stop reason and percent (C.PERCENTAGE_UNSET = -1), the requirements
         * not met right now (a [Requirements] bit set), the measured speed and the saved failure reason.
         * [short]: Media3 calls it finished, but part of the file is missing.
         */
        fun of(
            state: Int,
            stopReason: Int,
            percent: Float,
            notMetRequirements: Int,
            bytesPerSec: Long?,
            failure: String?,
            short: Boolean = false
        ): DownloadStatus {
            val pct = percent.takeIf { it >= 0f }
            return when (state) {
                Download.STATE_COMPLETED -> if (short) Failed(DownloadErrors.CUT_SHORT) else Done
                Download.STATE_FAILED -> Failed(failure ?: "Download failed")
                Download.STATE_REMOVING -> Removing
                // Klex only stops a download for one reason (the viewer paused it); any other reads the same.
                Download.STATE_STOPPED -> Paused(pct)
                Download.STATE_DOWNLOADING -> Downloading(pct, bytesPerSec)
                Download.STATE_QUEUED, Download.STATE_RESTARTING ->
                    waitingReason(notMetRequirements)?.let { Waiting(it) } ?: Queued
                else -> Failed(failure ?: "Interrupted – retry to start again")
            }
        }

        /** Why queued downloads aren't running, or null when nothing is holding them. */
        fun waitingReason(notMetRequirements: Int): String? = when {
            notMetRequirements and Requirements.NETWORK_UNMETERED != 0 -> "Waiting for Wi-Fi or Ethernet"
            notMetRequirements and Requirements.NETWORK != 0 -> "Waiting for a network"
            notMetRequirements and Requirements.DEVICE_STORAGE_NOT_LOW != 0 -> "Waiting for storage space"
            notMetRequirements != 0 -> "Waiting"
            else -> null
        }
    }
}

/** A download as listed: its record, where it stands and how much of it is on disk. */
data class DownloadEntry(
    val record: DownloadRecord,
    val status: DownloadStatus,
    val bytesDownloaded: Long
) {
    val id: String get() = record.id

    /** Space it takes now (what deleting it frees). */
    val onDiskBytes: Long get() = if (status is DownloadStatus.Done) maxOf(record.sizeBytes, bytesDownloaded) else bytesDownloaded

    /** Bytes still to fetch before it is done. */
    val remainingBytes: Long get() = if (status is DownloadStatus.Done) 0L else (record.sizeBytes - bytesDownloaded).coerceAtLeast(0L)
}
