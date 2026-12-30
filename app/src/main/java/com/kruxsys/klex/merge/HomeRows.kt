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

    /**
     * What kept a source's Home from loading, or null when it loaded (it may still be empty). One part failing
     * shows the other. ✅ Continue Watching can answer an empty list when it fails: with the hubs failed too,
     * a dropped connection read "Nothing here yet".
     */
    fun failure(continueWatching: Result<List<PlexItem>>, hubs: Result<List<PlexHub>>): Throwable? =
        hubs.exceptionOrNull()?.takeIf { continueWatching.getOrNull().isNullOrEmpty() }

    private fun idOf(h: PlexHub) = h.identifier.ifBlank { h.key ?: h.title }

    fun merged(sources: List<SourceHome>, pick: (List<PlexItem>) -> PlexItem, count: Int = 30): List<Row> {
        val all = sources.flatMap { it.continueWatching }.filter { it.type in BROWSABLE }
        val started = all.filter { it.viewOffsetMs > 0L }
        val cw = MediaMerge.merge(started) { MediaMerge.newest(it) ?: pick(it) }
            .sortedByDescending { it.lastViewedAt ?: 0L }.take(count)
        val nextUpRaw = (all.filter { it.viewOffsetMs <= 0L } +
                sources.flatMap { s -> s.hubs.filter { NEXT_UP.containsMatchIn(idOf(it)) }.flatMap { it.items } })
            .filter { it.type in BROWSABLE }
        val everything = sources.flatMap { s -> s.continueWatching + s.hubs.flatMap { it.items } }
        val nextUp = nextUp(nextUpRaw, cw, everything, pick).take(count)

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

    /**
     * The merged show an item belongs to: an episode's or season's show, a show itself (normalised title;
     * the items carry no show-level provider ids), or the item's own merge key for a movie.
     */
    fun showKeyOf(item: PlexItem): String? = when (item.type) {
        "episode", "season" -> MergeKeys.normaliseTitle(item.grandparentTitle).takeIf { it.isNotEmpty() }?.let { "show|$it" }
        "show" -> MergeKeys.normaliseTitle(item.title).takeIf { it.isNotEmpty() }?.let { "show|$it" }
        else -> MergeKeys.idKeys(item).firstOrNull() ?: MergeKeys.titleKey(item)
    }

    /**
     * Next Up, merged by **show**: one entry per show, from the source whose copy of the show was watched
     * most recently (any of its items' `lastViewedAt`; [pick] only when that is tied or unknown), carrying
     * the same episode on other sources as copies. ✅ A show already in Continue Watching is left out (each
     * source used to add its own next episode beside the one in progress). Newest show first.
     */
    fun nextUp(candidates: List<PlexItem>, continueWatching: List<PlexItem>, everything: List<PlexItem>, pick: (List<PlexItem>) -> PlexItem): List<PlexItem> {
        val inProgress = continueWatching.flatMap { MediaMerge.allCopies(it) }.mapNotNull(::showKeyOf).toSet()
        // When each source last watched each show.
        val watched = HashMap<String, Long>()
        for (it in everything + candidates) {
            val show = showKeyOf(it) ?: continue
            val at = it.lastViewedAt ?: continue
            val k = it.serverId + "|" + show
            if (at > (watched[k] ?: 0L)) watched[k] = at
        }
        val seen = HashSet<String>()
        val groups = LinkedHashMap<String, MutableList<PlexItem>>()
        for (c in candidates) {
            val show = showKeyOf(c) ?: continue
            if (show in inProgress) continue
            if (!seen.add(c.serverId + "|" + c.type + "|" + c.ratingKey)) continue
            groups.getOrPut(show) { mutableListOf() }.add(c)
        }
        val out = groups.map { (show, group) ->
            val at = { c: PlexItem -> watched[c.serverId + "|" + show] ?: 0L }
            val best = group.maxOf(at)
            val top = group.filter { at(it) == best }
            // One entry per source first (a source may list two episodes of a show), then the newest source.
            val chosen = if (best > 0L && top.map { it.serverId }.distinct().size == 1) top.first() else pick(top.distinctBy { it.serverId })
            val copies = group.filter { it !== chosen && it.serverId != chosen.serverId && MergeKeys.same(it, chosen) }
                .distinctBy { it.serverId }.map { it.copy(copies = emptyList()) }
            Triple(chosen.copy(copies = copies), best, show)
        }
        return out.withIndex().sortedWith(compareByDescending<IndexedValue<Triple<PlexItem, Long, String>>> { it.value.second }.thenBy { it.index })
            .map { it.value.first }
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
