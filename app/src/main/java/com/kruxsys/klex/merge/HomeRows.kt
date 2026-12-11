package com.kruxsys.klex.merge

import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem

/**
 * Home's rows when several sources are signed in (2.7.0). Pure.
 *
 * Merged: Continue Watching (partly watched, every source, last watched first, each title once — the
 * card is the copy holding the progress), Next Up (Jellyfin/Emby Next Up and Plex's On Deck episodes
 * not started yet, last watched first), Recently Added Movies and Recently Added TV (newest first), then
 * each source's other rows with its name. Merging off: each source's rows in turn, named after it.
 */
object HomeRows {

    /** One source's Home, as fetched. */
    data class SourceHome(val label: String, val continueWatching: List<PlexItem>, val hubs: List<PlexHub>)

    data class Row(val id: String, val title: String, val items: List<PlexItem>)

    const val CONTINUE_ID = "continueWatching"
    private val BROWSABLE = setOf("movie", "show", "season", "episode")
    private val CONTINUE = Regex("continue|ondeck|inprogress", RegexOption.IGNORE_CASE)
    private val NEXT_UP = Regex("nextup", RegexOption.IGNORE_CASE)
    private val RECENT = Regex("recent", RegexOption.IGNORE_CASE)

    private fun idOf(h: PlexHub) = h.identifier.ifBlank { h.key ?: h.title }

    fun merged(sources: List<SourceHome>, pick: (List<PlexItem>) -> PlexItem, count: Int = 30): List<Row> {
        val all = sources.flatMap { it.continueWatching }.filter { it.type in BROWSABLE }
        val started = all.filter { it.viewOffsetMs > 0L }
        val cw = MediaMerge.merge(started) { MediaMerge.newest(it) ?: pick(it) }
            .sortedByDescending { it.lastViewedAt ?: 0L }.take(count)
        val cwKeys = cw.flatMap { MediaMerge.allCopies(it) }.map { it.serverId + "|" + it.ratingKey }.toSet()

        val nextUpRaw = all.filter { it.viewOffsetMs <= 0L } +
                sources.flatMap { s -> s.hubs.filter { NEXT_UP.containsMatchIn(idOf(it)) }.flatMap { it.items } }
        val nextUp = MediaMerge.merge(nextUpRaw.filter { it.type in BROWSABLE && (it.serverId + "|" + it.ratingKey) !in cwKeys }, pick)
            .sortedByDescending { it.lastViewedAt ?: 0L }.take(count)

        val recent = sources.flatMap { s -> s.hubs.filter { RECENT.containsMatchIn(idOf(it)) }.flatMap { it.items } }.filter { it.type in BROWSABLE }
        val recentMovies = MediaMerge.merge(recent.filter { it.type == "movie" }, pick).sortedByDescending { it.addedAt ?: 0L }.take(count)
        val recentTv = MediaMerge.merge(recent.filter { it.type != "movie" }, pick).sortedByDescending { it.addedAt ?: 0L }.take(count)

        val rows = mutableListOf<Row>()
        if (cw.isNotEmpty()) rows += Row(CONTINUE_ID, "Continue Watching", cw)
        if (nextUp.isNotEmpty()) rows += Row("merged.nextup", "Next Up", nextUp)
        if (recentMovies.isNotEmpty()) rows += Row("merged.recent.movies", "Recently Added Movies", recentMovies)
        if (recentTv.isNotEmpty()) rows += Row("merged.recent.tv", "Recently Added TV", recentTv)
        // Anything else a server offers (Plex's other home rows), under its name.
        sources.forEachIndexed { i, s ->
            for (h in s.hubs) {
                val id = idOf(h)
                if (CONTINUE.containsMatchIn(id) || NEXT_UP.containsMatchIn(id) || RECENT.containsMatchIn(id)) continue
                val items = h.items.filter { it.type in BROWSABLE }
                if (items.isNotEmpty()) rows += Row("src$i.$id", "${h.title} · ${s.label}", items)
            }
        }
        return rows
    }

    /** Merging off: each source's own Home in turn (Continue Watching first), its rows named after it. */
    fun bySource(sources: List<SourceHome>, count: Int = 30): List<Row> = sources.flatMapIndexed { i, s ->
        val rows = mutableListOf<Row>()
        val cw = s.continueWatching.filter { it.type in BROWSABLE }.take(count)
        if (cw.isNotEmpty()) rows += Row(if (i == 0) CONTINUE_ID else "src$i.continue", "Continue Watching · ${s.label}", cw)
        for (h in s.hubs) {
            val id = idOf(h)
            if (cw.isNotEmpty() && id.contains("continue", ignoreCase = true)) continue
            val items = h.items.filter { it.type in BROWSABLE }
            if (items.isNotEmpty()) rows += Row("src$i.$id", "${h.title} · ${s.label}", items)
        }
        rows
    }
}
