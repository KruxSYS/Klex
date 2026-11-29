package com.kruxsys.klex.downloads

import java.util.Locale

/** The Downloads screen's statistics. */
data class DownloadStats(
    val movies: Int,
    val episodes: Int,
    val shows: Int,
    /** Full size of every download (finished or not). */
    val totalBytes: Long,
    /** What they take on disk now. */
    val onDiskBytes: Long,
    val completed: Int,
    val downloading: Int,
    /** Queued or waiting for a network. */
    val queued: Int,
    val paused: Int,
    val failed: Int,
    val watched: Int,
    val unwatched: Int,
    /** Bytes of every download that ever finished on this device (kept after deleting). */
    val lifetimeBytes: Long
) {
    companion object {
        fun of(entries: List<DownloadEntry>, lifetimeBytes: Long): DownloadStats {
            val records = entries.map { it.record }
            return DownloadStats(
                movies = records.count { !it.isEpisode },
                episodes = records.count { it.isEpisode },
                shows = records.mapNotNull { it.showKey }.toSet().size,
                totalBytes = records.sumOf { it.sizeBytes },
                onDiskBytes = entries.sumOf { it.onDiskBytes },
                completed = entries.count { it.status is DownloadStatus.Done },
                downloading = entries.count { it.status is DownloadStatus.Downloading },
                queued = entries.count { it.status is DownloadStatus.Queued || it.status is DownloadStatus.Waiting },
                paused = entries.count { it.status is DownloadStatus.Paused },
                failed = entries.count { it.status is DownloadStatus.Failed },
                watched = records.count { it.watched },
                unwatched = records.count { !it.watched },
                lifetimeBytes = lifetimeBytes
            )
        }
    }
}

/** One line of the Downloads list. */
sealed interface DownloadRow {
    val key: String

    data class Heading(val text: String) : DownloadRow {
        override val key get() = "h:$text"
    }

    /** A show's line above its episodes; OK offers deleting the show or one of its seasons. */
    data class Show(
        val showKey: String,
        val title: String,
        val episodes: Int,
        val bytes: Long,
        val seasons: List<Int?>
    ) : DownloadRow {
        override val key get() = "s:$showKey"
    }

    data class Season(val showKey: String, val number: Int?) : DownloadRow {
        override val key get() = "n:$showKey:$number"
        val label: String get() = number?.let { if (it == 0) "Specials" else "Season $it" } ?: "Other episodes"
    }

    data class Item(val entry: DownloadEntry) : DownloadRow {
        override val key get() = "i:${entry.id}"
    }
}

/** Ordering the Downloads list: movies A–Z, then shows A–Z with their seasons and episodes in order. Pure. */
object DownloadGrouping {
    fun sortKey(title: String?): String {
        val t = (title ?: "").trim().lowercase(Locale.ROOT)
        return when {
            t.startsWith("the ") -> t.removePrefix("the ")
            t.startsWith("a ") -> t.removePrefix("a ")
            else -> t
        }
    }

    fun rows(entries: List<DownloadEntry>): List<DownloadRow> {
        val out = ArrayList<DownloadRow>()
        val movies = entries.filter { !it.record.isEpisode }
            .sortedWith(compareBy({ sortKey(it.record.title) }, { it.record.year ?: 0 }, { it.id }))
        val episodes = entries.filter { it.record.isEpisode }
        if (movies.isNotEmpty()) {
            out += DownloadRow.Heading("Movies")
            movies.mapTo(out) { DownloadRow.Item(it) }
        }
        if (episodes.isEmpty()) return out
        out += DownloadRow.Heading("TV shows")
        val shows = episodes.groupBy { it.record.showKey!! }
            .entries.sortedWith(compareBy({ sortKey(it.value.first().record.showTitle) }, { it.key }))
        for ((showKey, eps) in shows) {
            val seasons = eps.map { it.record.seasonNumber }.distinct().sortedWith(nullsLast(naturalOrder()))
            out += DownloadRow.Show(
                showKey = showKey,
                title = eps.first().record.showTitle ?: "Unknown show",
                episodes = eps.size,
                bytes = eps.sumOf { it.record.sizeBytes },
                seasons = seasons
            )
            for (season in seasons) {
                out += DownloadRow.Season(showKey, season)
                eps.filter { it.record.seasonNumber == season }
                    .sortedWith(compareBy(nullsLast(naturalOrder<Int>())) { it: DownloadEntry -> it.record.episodeNumber }.thenBy { it.id })
                    .mapTo(out) { DownloadRow.Item(it) }
            }
        }
        return out
    }
}

/** Which downloads a bulk delete takes, and what it frees. Pure. */
object DownloadSelection {
    fun watched(entries: List<DownloadEntry>): List<DownloadEntry> = entries.filter { it.record.watched }

    fun show(entries: List<DownloadEntry>, showKey: String): List<DownloadEntry> = entries.filter { it.record.showKey == showKey }

    fun season(entries: List<DownloadEntry>, showKey: String, season: Int?): List<DownloadEntry> =
        entries.filter { it.record.showKey == showKey && it.record.seasonNumber == season }

    /** Space deleting [entries] gives back. */
    fun bytesFreed(entries: List<DownloadEntry>): Long = entries.sumOf { it.onDiskBytes }

    /** "Delete 4 watched downloads? Frees 9.1 GB". */
    fun confirmTitle(what: String, entries: List<DownloadEntry>): String =
        "Delete $what? Frees ${DownloadFormat.size(bytesFreed(entries))}"
}

/** Settings › Downloads › Storage limit, and whether a new download fits. Pure. */
object StorageLimit {
    /** The choices in GB; 0 = no limit. */
    val OPTIONS_GB = listOf(0, 5, 10, 25, 50, 100)

    const val GB = 1_000_000_000L

    /** Free space always left on the device. */
    const val SPACE_MARGIN = 500_000_000L

    fun label(gb: Int): String = if (gb <= 0) "No limit" else "$gb GB"

    sealed interface Result {
        data object Ok : Result
        data class OverLimit(val limitBytes: Long, val wouldUseBytes: Long) : Result
        data class NoSpace(val neededBytes: Long, val freeBytes: Long) : Result
    }

    /**
     * Can [newBytes] more be downloaded? [committedBytes] is the full size of every existing download (finished
     * or not), [remainingBytes] what those still have to fetch, [freeBytes] the volume's free space now.
     */
    fun check(newBytes: Long, committedBytes: Long, remainingBytes: Long, limitGb: Int, freeBytes: Long): Result {
        if (limitGb > 0) {
            val limit = limitGb * GB
            val wouldUse = committedBytes + newBytes
            if (wouldUse > limit) return Result.OverLimit(limit, wouldUse)
        }
        val needed = newBytes + remainingBytes
        if (needed > freeBytes - SPACE_MARGIN) return Result.NoSpace(needed, freeBytes)
        return Result.Ok
    }

    fun message(r: Result): String? = when (r) {
        Result.Ok -> null
        is Result.OverLimit ->
            "Over your ${DownloadFormat.size(r.limitBytes)} download limit (this would use ${DownloadFormat.size(r.wouldUseBytes)}). " +
                "Raise it in Settings › Downloads or delete some."
        is Result.NoSpace ->
            "Not enough free space on this device (needs ${DownloadFormat.size(r.neededBytes)}, ${DownloadFormat.size(r.freeBytes.coerceAtLeast(0))} free)."
    }
}

/** Progress made on a download's local copy, and what Plex is told later. Pure. */
object OfflineProgress {
    /** Played this far, it counts as watched (and Plex gets a scrobble). */
    const val WATCHED_FRACTION = 0.9

    fun isWatched(posMs: Long, durMs: Long?): Boolean = durMs != null && durMs > 0 && posMs >= durMs * WATCHED_FRACTION

    /** Two reports for one title: the newer position wins; once watched it stays a scrobble. */
    fun merge(old: PendingReport?, new: PendingReport): PendingReport {
        if (old == null) return new
        val newer = if (new.atMs >= old.atMs) new else old
        return newer.copy(scrobble = old.scrobble || new.scrobble)
    }

    /**
     * [r] after playing its local copy to [posMs]: the resume point (back to 0 once watched) and the watched
     * flag; [queueReport] (played offline) adds or merges the report Plex gets on the next contact.
     */
    fun afterPlay(r: DownloadRecord, posMs: Long, durMs: Long?, nowMs: Long, queueReport: Boolean): DownloadRecord {
        val dur = durMs?.takeIf { it > 0 } ?: r.durationMs
        val watchedNow = isWatched(posMs, dur)
        val pending = if (queueReport) merge(r.pendingReport, PendingReport(posMs, dur, nowMs, watchedNow)) else r.pendingReport
        return r.copy(
            resumeMs = if (watchedNow) 0L else posMs.coerceAtLeast(0L),
            watched = r.watched || watchedNow,
            pendingReport = pending
        )
    }

    /** Resume bar fraction for a record, or null when there's nothing to resume. */
    fun progress(r: DownloadRecord): Float? {
        val dur = r.durationMs ?: return null
        if (dur <= 0 || r.resumeMs <= 0) return null
        return (r.resumeMs.toFloat() / dur).coerceIn(0f, 1f)
    }
}
