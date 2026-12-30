package com.kruxsys.klex.downloads

import java.util.Locale

/** Words and numbers for downloads. Pure. */
object DownloadFormat {

    /** 1 GB = 1000³ bytes, as Android's storage settings count. "0 B", "512 KB", "4.2 GB", "112 GB". */
    fun size(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L)
        if (b < 1000L) return "$b B"
        val units = listOf("KB", "MB", "GB", "TB")
        var value = b / 1000.0
        var unit = 0
        while (value >= 999.95 && unit < units.lastIndex) {
            value /= 1000.0
            unit++
        }
        return if (value >= 100) String.format(Locale.ROOT, "%.0f %s", value, units[unit])
        else String.format(Locale.ROOT, "%.1f %s", value, units[unit])
    }

    /** "3.1 MB/s". */
    fun speed(bytesPerSec: Long): String = size(bytesPerSec) + "/s"

    /** "42%" (floored, so 99.9 never shows as done). */
    fun percent(p: Float): String = "${p.toInt().coerceIn(0, 100)}%"

    /** "S01E02", or what's known of it. */
    fun episodeCode(season: Int?, episode: Int?): String? = when {
        season != null && episode != null -> String.format(Locale.ROOT, "S%02dE%02d", season, episode)
        episode != null -> String.format(Locale.ROOT, "E%02d", episode)
        season != null -> String.format(Locale.ROOT, "S%02d", season)
        else -> null
    }

    /** "Show · S01E02 · Title" for an episode, the title (and year) for a movie. */
    fun displayTitle(r: DownloadRecord): String =
        if (r.isEpisode) listOfNotNull(r.showTitle, episodeCode(r.seasonNumber, r.episodeNumber), r.title).joinToString(" · ")
        else listOfNotNull(r.title, r.year?.let { "($it)" }).joinToString(" ")

    /** "1080p HEVC · EAC3 5.1 · HDR10". */
    fun qualitySummary(resolution: String?, videoCodec: String?, audioCodec: String?, audioChannels: Int?, hdr: String?): String? {
        val res = resolution?.lowercase(Locale.ROOT)?.let {
            when {
                it == "4k" -> "4K"
                it == "sd" -> "SD"
                it.all(Char::isDigit) -> "${it}p"
                else -> it.uppercase(Locale.ROOT)
            }
        }
        val video = listOfNotNull(res, videoCodec?.let(::codecName)).joinToString(" ").takeIf { it.isNotBlank() }
        val audio = listOfNotNull(audioCodec?.let(::codecName), audioChannels?.let(::channelsName)).joinToString(" ").takeIf { it.isNotBlank() }
        return listOfNotNull(video, audio, hdr).joinToString(" · ").takeIf { it.isNotBlank() }
    }

    private fun codecName(c: String): String = when (c.lowercase(Locale.ROOT)) {
        "h264" -> "H.264"
        "hevc", "h265" -> "HEVC"
        else -> c.uppercase(Locale.ROOT)
    }

    private fun channelsName(n: Int): String = when (n) {
        1 -> "Mono"
        2 -> "Stereo"
        6 -> "5.1"
        8 -> "7.1"
        else -> "${n}ch"
    }

    /** The state line on the Downloads screen. */
    fun statusLine(s: DownloadStatus): String = when (s) {
        DownloadStatus.Queued -> "Queued"
        is DownloadStatus.Waiting -> s.reason
        is DownloadStatus.Downloading -> listOfNotNull(
            "Downloading" + (s.percent?.let { " " + percent(it) } ?: ""),
            s.bytesPerSec?.takeIf { it > 0 }?.let(::speed)
        ).joinToString(" · ")
        is DownloadStatus.Paused -> "Paused" + (s.percent?.let { " " + percent(it) } ?: "")
        is DownloadStatus.Failed -> "Failed: ${s.reason}"
        DownloadStatus.Done -> "Downloaded"
        DownloadStatus.Removing -> "Deleting…"
    }

    /** A Details button's label for a title in [s]; null = not downloaded ("Download"). */
    fun buttonLabel(s: DownloadStatus?): String = when (s) {
        null -> "Download"
        DownloadStatus.Queued, is DownloadStatus.Waiting -> "Queued"
        is DownloadStatus.Downloading -> "Downloading" + (s.percent?.let { " " + percent(it) } ?: "")
        is DownloadStatus.Paused -> "Paused" + (s.percent?.let { " " + percent(it) } ?: "")
        is DownloadStatus.Failed -> "Download failed"
        DownloadStatus.Done -> "Downloaded"
        DownloadStatus.Removing -> "Deleting…"
    }

    /** The short badge on an episode card, or null when it isn't downloaded. */
    fun badge(s: DownloadStatus?): String? = when (s) {
        null, DownloadStatus.Removing -> null
        DownloadStatus.Done -> "Downloaded"
        is DownloadStatus.Downloading -> "Downloading" + (s.percent?.let { " " + percent(it) } ?: "")
        is DownloadStatus.Paused -> "Download paused"
        is DownloadStatus.Failed -> "Download failed"
        DownloadStatus.Queued, is DownloadStatus.Waiting -> "Download queued"
    }

    /** The Downloads screen's figures, label and value; one that is nothing to speak of reads "0", never blank. */
    fun figures(s: DownloadStats): List<Pair<String, String>> {
        val waiting = s.queued + s.paused
        return listOf(
            "Movies" to s.movies.toString(),
            "Episodes" to s.episodes.toString() + if (s.shows > 0) " · ${count(s.shows, "show")}" else "",
            "Ready to watch" to s.completed.toString(),
            "Watched" to "${s.watched} of ${s.watched + s.unwatched}",
            "In progress" to if (waiting > 0) "${s.downloading} · $waiting waiting" else s.downloading.toString(),
            "Failed" to s.failed.toString(),
            "Total size" to size(s.totalBytes),
            "Downloaded to date" to size(s.lifetimeBytes)
        )
    }

    /** "3 episodes", "1 movie". */
    fun count(n: Int, one: String, many: String = one + "s"): String = "$n ${if (n == 1) one else many}"
}
