package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.downloads.DownloadRecord
import com.kruxsys.klex.ui.common.formatRuntime

/**
 * What the player calls an item: an episode is its show, then "S1 E2  ·  Title"; a movie its title, then year and
 * length. [art] is the picture behind the loading view (an episode's still, a movie's backdrop). Pure.
 */
data class ItemTitle(val title: String, val subtitle: String = "", val art: String? = null) {

    companion object {
        private const val SEP = "  ·  "

        fun of(m: PlexPlaybackMeta): ItemTitle =
            if (m.type.equals("episode", ignoreCase = true)) episode(m.grandparentTitle ?: m.seriesTitle, m.title, m.parentIndex, m.index, m.thumb ?: m.art)
            else movie(m.title, m.year, m.durationMs, m.art)

        fun of(item: PlexItem): ItemTitle =
            if (item.type.equals("episode", ignoreCase = true)) episode(item.grandparentTitle, item.title, item.parentIndex, item.index, item.thumb ?: item.art)
            else movie(item.title, item.year, item.durationMs, item.art)

        /** A movie's page. */
        fun of(d: PlexDetails): ItemTitle = movie(d.title, d.year, d.durationMs, d.art)

        /** A download, whose artwork may be out of reach. */
        fun of(r: DownloadRecord): ItemTitle =
            if (r.isEpisode) episode(r.showTitle, r.title, r.seasonNumber, r.episodeNumber, null) else movie(r.title, r.year, r.durationMs, null)

        fun of(e: PlexEpisode, show: String?): ItemTitle = episode(show, e.title, e.seasonIndex, e.episodeIndex, e.thumb)

        private fun movie(title: String, year: Int?, durationMs: Long?, art: String?) =
            ItemTitle(title, listOfNotNull(year?.toString(), durationMs?.takeIf { it > 0 }?.let(::formatRuntime)).joinToString(SEP), art)

        private fun episode(show: String?, title: String, season: Int?, index: Int?, art: String?): ItemTitle {
            val number = numbers(season, index)
            return if (show.isNullOrBlank()) ItemTitle(title, number, art)
            else ItemTitle(show, listOf(number, title).filter { it.isNotBlank() }.joinToString(SEP), art)
        }

        /** "S1 E2". */
        fun numbers(season: Int?, index: Int?): String =
            listOfNotNull(season?.let { "S$it" }, index?.let { "E$it" }).joinToString(" ")
    }
}
