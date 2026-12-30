package com.kruxsys.klex.downloads

import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.scheduler.Requirements
import com.kruxsys.klex.PlexPlaybackParser
import com.kruxsys.klex.PlexStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val S = "0000000000000000000000000000000000000000"

private fun movie(key: String, title: String, size: Long = 1_000_000_000L, watched: Boolean = false, year: Int? = null) =
    DownloadRecord(
        id = DownloadUrls.idFor(S, key), serverId = S, serverName = "Example", ratingKey = key, type = "movie",
        title = title, year = year, durationMs = 6_000_000L, partId = "p$key", partKey = "/library/parts/$key/1/file.mkv",
        sizeBytes = size, addedAt = 0L, watched = watched
    )

private fun episode(key: String, show: String, season: Int?, ep: Int?, size: Long = 500_000_000L, watched: Boolean = false, showKey: String = show) =
    DownloadRecord(
        id = DownloadUrls.idFor(S, key), serverId = S, serverName = "Example", ratingKey = key, type = "episode",
        title = "Episode $ep", showTitle = show, showRatingKey = showKey, seasonNumber = season, episodeNumber = ep,
        durationMs = 1_500_000L, partId = "p$key", partKey = "/library/parts/$key/1/file.mkv", sizeBytes = size, addedAt = 0L,
        watched = watched
    )

private fun done(r: DownloadRecord) = DownloadEntry(r, DownloadStatus.Done, r.sizeBytes)

class DownloadFormatTest {
    @Test
    fun sizes() {
        assertEquals("0 B", DownloadFormat.size(0))
        assertEquals("999 B", DownloadFormat.size(999))
        assertEquals("1.0 KB", DownloadFormat.size(1000))
        assertEquals("512 KB", DownloadFormat.size(512_000))
        assertEquals("4.2 MB", DownloadFormat.size(4_200_000))
        assertEquals("23.4 GB", DownloadFormat.size(23_400_000_000))
        assertEquals("112 GB", DownloadFormat.size(112_000_000_000))
        assertEquals("1.0 GB", DownloadFormat.size(999_990_000))
        assertEquals("1.5 TB", DownloadFormat.size(1_500_000_000_000))
        assertEquals("0 B", DownloadFormat.size(-5))
    }

    @Test
    fun speedAndPercent() {
        assertEquals("3.1 MB/s", DownloadFormat.speed(3_100_000))
        assertEquals("42%", DownloadFormat.percent(42.9f))
        assertEquals("99%", DownloadFormat.percent(99.9f))
        assertEquals("100%", DownloadFormat.percent(100f))
    }

    @Test
    fun titles() {
        assertEquals("Example Show · S01E02 · Episode 2", DownloadFormat.displayTitle(episode("1", "Example Show", 1, 2)))
        assertEquals("Example Show · E07 · Episode 7", DownloadFormat.displayTitle(episode("1", "Example Show", null, 7)))
        assertEquals("Example Movie (2020)", DownloadFormat.displayTitle(movie("1", "Example Movie", year = 2020)))
        assertEquals("Example Movie", DownloadFormat.displayTitle(movie("1", "Example Movie")))
    }

    @Test
    fun quality() {
        assertEquals("1080p HEVC · EAC3 5.1", DownloadFormat.qualitySummary("1080", "hevc", "eac3", 6, null))
        assertEquals("4K HEVC · TRUEHD 7.1 · Dolby Vision", DownloadFormat.qualitySummary("4k", "hevc", "truehd", 8, "Dolby Vision"))
        assertEquals("SD H.264 · AAC Stereo", DownloadFormat.qualitySummary("sd", "h264", "aac", 2, null))
        assertNull(DownloadFormat.qualitySummary(null, null, null, null, null))
    }

    @Test
    fun stateLabels() {
        assertEquals("Queued", DownloadFormat.statusLine(DownloadStatus.Queued))
        assertEquals("Downloading 42% · 3.1 MB/s", DownloadFormat.statusLine(DownloadStatus.Downloading(42f, 3_100_000)))
        assertEquals("Downloading", DownloadFormat.statusLine(DownloadStatus.Downloading(null, null)))
        assertEquals("Paused 10%", DownloadFormat.statusLine(DownloadStatus.Paused(10.5f)))
        assertEquals("Failed: Server unavailable", DownloadFormat.statusLine(DownloadStatus.Failed("Server unavailable")))
        assertEquals("Downloaded", DownloadFormat.statusLine(DownloadStatus.Done))
        assertEquals("Download", DownloadFormat.buttonLabel(null))
        assertEquals("Downloading 42%", DownloadFormat.buttonLabel(DownloadStatus.Downloading(42f, null)))
        assertEquals("Downloaded", DownloadFormat.buttonLabel(DownloadStatus.Done))
        assertEquals("Queued", DownloadFormat.buttonLabel(DownloadStatus.Waiting("Waiting for Wi-Fi or Ethernet")))
        assertNull(DownloadFormat.badge(null))
        assertEquals("Downloading 42%", DownloadFormat.badge(DownloadStatus.Downloading(42f, null)))
    }
}

class DownloadStatusTest {
    @Test
    fun mapsMedia3States() {
        assertEquals(DownloadStatus.Done, DownloadStatus.of(Download.STATE_COMPLETED, 0, 100f, 0, null, null))
        assertEquals(DownloadStatus.Queued, DownloadStatus.of(Download.STATE_QUEUED, 0, -1f, 0, null, null))
        assertEquals(DownloadStatus.Downloading(42f, 1000L), DownloadStatus.of(Download.STATE_DOWNLOADING, 0, 42f, 0, 1000L, null))
        assertEquals(DownloadStatus.Downloading(null, null), DownloadStatus.of(Download.STATE_DOWNLOADING, 0, -1f, 0, null, null))
        assertEquals(DownloadStatus.Paused(10f), DownloadStatus.of(Download.STATE_STOPPED, DownloadStatus.STOP_REASON_PAUSED, 10f, 0, null, null))
        assertEquals(DownloadStatus.Failed("Server unavailable"), DownloadStatus.of(Download.STATE_FAILED, 0, 5f, 0, null, "Server unavailable"))
        assertEquals(DownloadStatus.Failed("Download failed"), DownloadStatus.of(Download.STATE_FAILED, 0, 5f, 0, null, null))
        assertEquals(DownloadStatus.Removing, DownloadStatus.of(Download.STATE_REMOVING, 0, 5f, 0, null, null))
        assertTrue(DownloadStatus.of(DownloadStatus.STATE_MISSING, 0, -1f, 0, null, null) is DownloadStatus.Failed)
    }

    @Test
    fun queuedWaitsForTheNetwork() {
        assertEquals(
            DownloadStatus.Waiting("Waiting for Wi-Fi or Ethernet"),
            DownloadStatus.of(Download.STATE_QUEUED, 0, 30f, Requirements.NETWORK_UNMETERED, null, null)
        )
        assertEquals(
            DownloadStatus.Waiting("Waiting for a network"),
            DownloadStatus.of(Download.STATE_QUEUED, 0, 30f, Requirements.NETWORK, null, null)
        )
        // A finished download isn't "waiting", whatever the network.
        assertEquals(DownloadStatus.Done, DownloadStatus.of(Download.STATE_COMPLETED, 0, 100f, Requirements.NETWORK, null, null))
    }

    @Test
    fun activeAndUnfinished() {
        assertTrue(DownloadStatus.Paused(1f).isUnfinished)
        assertFalse(DownloadStatus.Paused(1f).isActive)
        assertFalse(DownloadStatus.Done.isUnfinished)
        assertFalse(DownloadStatus.Failed("x").isUnfinished)
        assertTrue(DownloadStatus.Queued.isActive)
    }

    @Test
    fun errorWords() {
        assertEquals(DownloadErrors.SIGN_IN, DownloadErrors.reason(DownloadAuthException(DownloadErrors.SIGN_IN)))
        assertEquals("Server unavailable", DownloadErrors.reason(java.io.IOException("x", java.net.UnknownHostException("h"))))
        assertEquals("Not enough space on this device", DownloadErrors.reason(java.io.IOException("write failed: ENOSPC")))
        assertEquals(DownloadErrors.SIGN_IN, DownloadErrors.httpReason(401))
        assertEquals("The file is no longer on the server", DownloadErrors.httpReason(404))
    }
}

class DownloadStatsTest {
    @Test
    fun aggregates() {
        val entries = listOf(
            done(movie("1", "A", size = 2_000_000_000L, watched = true)),
            DownloadEntry(movie("2", "B", size = 1_000_000_000L), DownloadStatus.Downloading(50f, null), 500_000_000L),
            done(episode("3", "Show One", 1, 1, watched = true)),
            DownloadEntry(episode("4", "Show One", 1, 2), DownloadStatus.Queued, 0L),
            DownloadEntry(episode("5", "Show Two", 2, 1), DownloadStatus.Failed("x"), 100L),
            DownloadEntry(episode("6", "Show Two", 2, 2), DownloadStatus.Paused(10f), 50_000_000L),
            DownloadEntry(episode("7", "Show Two", 2, 3), DownloadStatus.Waiting("w"), 0L)
        )
        val s = DownloadStats.of(entries, lifetimeBytes = 9_000_000_000L)
        assertEquals(2, s.movies)
        assertEquals(5, s.episodes)
        assertEquals(2, s.shows)
        assertEquals(3_000_000_000L + 5 * 500_000_000L, s.totalBytes)
        assertEquals(2_000_000_000L + 500_000_000L + 500_000_000L + 100L + 50_000_000L, s.onDiskBytes)
        assertEquals(2, s.completed)
        assertEquals(1, s.downloading)
        assertEquals(2, s.queued)
        assertEquals(1, s.paused)
        assertEquals(1, s.failed)
        assertEquals(2, s.watched)
        assertEquals(5, s.unwatched)
        assertEquals(9_000_000_000L, s.lifetimeBytes)
        assertEquals(
            listOf(
                "Movies" to "2", "Episodes" to "5 · 2 shows", "Ready to watch" to "2", "Watched" to "2 of 7",
                "In progress" to "1 · 3 waiting", "Failed" to "1",
                "Total size" to DownloadFormat.size(s.totalBytes), "Downloaded to date" to DownloadFormat.size(s.lifetimeBytes)
            ),
            DownloadFormat.figures(s)
        )
    }

    @Test
    fun empty() {
        val s = DownloadStats.of(emptyList(), 0L)
        assertEquals(0, s.movies + s.episodes + s.shows + s.completed)
        assertEquals(0L, s.totalBytes)
        val figures = DownloadFormat.figures(s).toMap()
        assertEquals("0", figures["Episodes"])
        assertEquals("0", figures["In progress"])
    }

    @Test
    fun sameShowTitleOnTwoServersCountsTwice() {
        val a = episode("1", "Show", 1, 1)
        val b = a.copy(id = "other-1", serverId = "1111")
        assertEquals(2, DownloadStats.of(listOf(done(a), done(b)), 0L).shows)
    }
}

class DownloadGroupingTest {
    @Test
    fun moviesThenShowsSeasonsEpisodes() {
        val entries = listOf(
            done(episode("10", "Zeta Show", 2, 1)),
            done(movie("1", "The Beta")),
            done(episode("11", "Alpha Show", 1, 3)),
            done(episode("12", "Alpha Show", 1, 1)),
            done(movie("2", "Alpha")),
            done(episode("13", "Alpha Show", null, 5)),
            done(episode("14", "Zeta Show", 1, 9))
        )
        val rows = DownloadGrouping.rows(entries)
        val shape = rows.map {
            when (it) {
                is DownloadRow.Heading -> "H:${it.text}"
                is DownloadRow.Show -> "S:${it.title}:${it.episodes}"
                is DownloadRow.Season -> "N:${it.label}"
                is DownloadRow.Item -> "I:${it.entry.record.ratingKey}"
            }
        }
        assertEquals(
            listOf(
                "H:Movies", "I:2", "I:1",
                "H:TV shows",
                "S:Alpha Show:3", "N:Season 1", "I:12", "I:11", "N:Other episodes", "I:13",
                "S:Zeta Show:2", "N:Season 1", "I:14", "N:Season 2", "I:10"
            ),
            shape
        )
        val alpha = rows.filterIsInstance<DownloadRow.Show>().first()
        assertEquals(listOf(1, null), alpha.seasons)
        assertEquals(1_500_000_000L, alpha.bytes)
    }

    @Test
    fun noHeadingsForEmptyGroups() {
        assertTrue(DownloadGrouping.rows(emptyList()).isEmpty())
        val onlyMovies = DownloadGrouping.rows(listOf(done(movie("1", "A"))))
        assertEquals(2, onlyMovies.size)
        assertEquals(DownloadRow.Heading("Movies"), onlyMovies[0])
    }

    @Test
    fun keysAreUnique() {
        val rows = DownloadGrouping.rows(listOf(done(episode("1", "S", 1, 1)), done(episode("2", "T", 1, 1)), done(movie("3", "M"))))
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
    }
}

class DownloadSelectionTest {
    private val entries = listOf(
        done(movie("1", "A", size = 2_000_000_000L, watched = true)),
        DownloadEntry(movie("2", "B", size = 1_000_000_000L, watched = true), DownloadStatus.Downloading(50f, null), 400_000_000L),
        done(movie("3", "C")),
        done(episode("4", "Show", 1, 1, watched = true)),
        done(episode("5", "Show", 1, 2)),
        done(episode("6", "Show", 2, 1))
    )

    @Test
    fun deleteWatched() {
        val picked = DownloadSelection.watched(entries)
        assertEquals(listOf("1", "2", "4"), picked.map { it.record.ratingKey })
        assertEquals(2_000_000_000L + 400_000_000L + 500_000_000L, DownloadSelection.bytesFreed(picked))
        assertEquals("Delete 3 watched downloads? Frees 2.9 GB", DownloadSelection.confirmTitle("3 watched downloads", picked))
    }

    @Test
    fun deleteShowOrSeason() {
        val key = "$S/Show"
        assertEquals(listOf("4", "5", "6"), DownloadSelection.show(entries, key).map { it.record.ratingKey })
        assertEquals(listOf("4", "5"), DownloadSelection.season(entries, key, 1).map { it.record.ratingKey })
        assertEquals(1_000_000_000L, DownloadSelection.bytesFreed(DownloadSelection.season(entries, key, 1)))
        assertTrue(DownloadSelection.season(entries, key, 3).isEmpty())
    }
}

class StorageLimitTest {
    private val gb = StorageLimit.GB

    @Test
    fun noLimitOnlyNeedsSpace() {
        assertEquals(StorageLimit.Result.Ok, StorageLimit.check(10 * gb, 100 * gb, 0, 0, 50 * gb))
    }

    @Test
    fun overTheLimitCountsQueuedDownloads() {
        val r = StorageLimit.check(3 * gb, 23 * gb, 5 * gb, 25, 500 * gb)
        assertEquals(StorageLimit.Result.OverLimit(25 * gb, 26 * gb), r)
        assertEquals(
            "Over your 25.0 GB download limit (this would use 26.0 GB). Raise it in Settings › Downloads or delete some.",
            StorageLimit.message(r)
        )
        assertEquals(StorageLimit.Result.Ok, StorageLimit.check(2 * gb, 23 * gb, 5 * gb, 25, 500 * gb))
    }

    @Test
    fun spaceCountsWhatOthersStillNeedAndAMargin() {
        // 4 GB free: a 2 GB file plus 1.6 GB still owed by queued downloads leaves less than the margin.
        val r = StorageLimit.check(2 * gb, 0, 1_600_000_000L, 0, 4 * gb)
        assertTrue(r is StorageLimit.Result.NoSpace)
        assertEquals("Not enough free space on this device (needs 3.6 GB, 4.0 GB free).", StorageLimit.message(r))
        assertEquals(StorageLimit.Result.Ok, StorageLimit.check(2 * gb, 0, 1_000_000_000L, 0, 4 * gb))
    }

    @Test
    fun labels() {
        assertEquals("No limit", StorageLimit.label(0))
        assertEquals("25 GB", StorageLimit.label(25))
        assertNull(StorageLimit.message(StorageLimit.Result.Ok))
    }
}

class OfflineProgressTest {
    @Test
    fun threshold() {
        assertFalse(OfflineProgress.isWatched(899_999, 1_000_000))
        assertTrue(OfflineProgress.isWatched(900_000, 1_000_000))
        assertFalse(OfflineProgress.isWatched(900_000, null))
        assertFalse(OfflineProgress.isWatched(900_000, 0))
    }

    @Test
    fun mergeKeepsTheNewestPositionAndStickyScrobble() {
        val watched = PendingReport(950_000, 1_000_000, 100, scrobble = true)
        val later = PendingReport(10_000, 1_000_000, 200, scrobble = false)
        assertEquals(PendingReport(10_000, 1_000_000, 200, scrobble = true), OfflineProgress.merge(watched, later))
        assertEquals(PendingReport(10_000, 1_000_000, 200, scrobble = true), OfflineProgress.merge(later, watched))
        assertEquals(later, OfflineProgress.merge(null, later))
    }

    @Test
    fun afterPlayOffline() {
        val r = movie("1", "A")
        val partly = OfflineProgress.afterPlay(r, 1_000_000, 6_000_000, nowMs = 10, queueReport = true)
        assertEquals(1_000_000L, partly.resumeMs)
        assertFalse(partly.watched)
        assertEquals(PendingReport(1_000_000, 6_000_000, 10, false), partly.pendingReport)

        val finished = OfflineProgress.afterPlay(partly, 5_500_000, 6_000_000, nowMs = 20, queueReport = true)
        assertEquals(0L, finished.resumeMs)
        assertTrue(finished.watched)
        assertEquals(PendingReport(5_500_000, 6_000_000, 20, true), finished.pendingReport)
    }

    @Test
    fun afterPlayOnlineQueuesNothing() {
        val r = movie("1", "A")
        val next = OfflineProgress.afterPlay(r, 1_000_000, null, nowMs = 10, queueReport = false)
        assertNull(next.pendingReport)
        assertEquals(1_000_000L, next.resumeMs)
        assertEquals(1_000_000f / 6_000_000f, OfflineProgress.progress(next)!!, 0.0001f)
        assertNull(OfflineProgress.progress(r))
    }
}

class PlaybackMetaParseTest {
    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("downloads/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun storedReplyGivesTheSameMeta() {
        val m = PlexPlaybackParser.parseXml(fixture("meta_episode.xml"), "1102")
        assertEquals("episode", m.type)
        assertEquals("Second Episode", m.title)
        assertEquals("Example Show", m.grandparentTitle)
        assertEquals(1, m.parentIndex)
        assertEquals(2, m.index)
        assertEquals("2102", m.partId)
        assertEquals("/library/parts/2102/1600000000/file.mp4", m.partKey)
        assertEquals(450_000_000L, m.partSize)
        assertEquals(6, m.audioChannels)
        assertEquals("mp4", m.mediaContainer)
        assertEquals("HDR10", m.hdrFormat)
        assertEquals(2, m.chapters.size)
        assertEquals("Part Two", m.chapters[1].title)
        assertEquals(listOf("intro", "credits"), m.markers.map { it.type })
        val subs = m.streams.filter { it.streamType == PlexStream.SUBTITLE }
        assertEquals(listOf("5003", "5004"), subs.map { it.id })
        assertEquals("/library/streams/5003", subs[0].key)
        assertEquals("5002", m.streams.first { it.streamType == PlexStream.AUDIO }.id)
        assertTrue(m.viewedBefore == true)
        assertEquals(60_000L, m.viewOffsetMs)
    }
}
