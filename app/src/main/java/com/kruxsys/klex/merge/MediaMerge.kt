package com.kruxsys.klex.merge

import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexItem

/**
 * Collapses copies of one title from several servers into one card (2.7.0). Pure.
 *
 * - The same item listed twice (same server and key) counts once. Items are grouped with [MergeKeys.same];
 *   a group never takes two items from one server (a server's own duplicates stay separate) and never
 *   mixes kinds. Best-effort: no shared id and a different
 *   title or year leaves the copies apart.
 * - The result keeps the order of each group's first item. Each merged card is the copy [pick] chooses,
 *   carrying the others in [PlexItem.copies], and shows the **most recently watched** copy's progress
 *   and watched state ([withNewestState]). A single copy comes back unchanged.
 */
object MediaMerge {

    fun merge(items: List<PlexItem>, pick: (List<PlexItem>) -> PlexItem = { it.first() }): List<PlexItem> {
        val groups = ArrayList<MutableList<PlexItem>>()
        val byKey = HashMap<String, MutableList<Int>>()
        val seen = HashSet<String>()
        for (item in items) {
            // The very same item twice (one server's Continue Watching and Next Up both list it): once.
            if (!seen.add(item.serverId + "|" + item.type + "|" + item.ratingKey)) continue
            val flat = item.copies.isEmpty()
            val keys = MergeKeys.idKeys(item) + listOfNotNull(MergeKeys.titleKey(item))
            val candidates = keys.flatMap { byKey[it].orEmpty() }.distinct().sorted()
            val target = if (!flat || MergeKeys.kindOf(item) == null) null else candidates.firstOrNull { g ->
                val group = groups[g]
                group.none { it.serverId == item.serverId } && group.all { MergeKeys.same(it, item) }
            }
            val index = target ?: groups.size.also { groups.add(mutableListOf()) }
            groups[index].add(item)
            keys.forEach { byKey.getOrPut(it) { mutableListOf() }.add(index) }
        }
        return groups.map { group ->
            if (group.size == 1) group[0] else {
                val chosen = pick(group)
                withNewestState(chosen.copy(copies = group.filter { it !== chosen }.map { it.copy(copies = emptyList()) }), group)
            }
        }
    }

    /** The copy watched most recently (null when none was ever watched). */
    fun newest(group: List<PlexItem>): PlexItem? =
        group.filter { (it.lastViewedAt ?: 0L) > 0L }.maxByOrNull { it.lastViewedAt ?: 0L }

    /**
     * [card] with the progress and watched state of the copy watched last: a title half-watched on Jellyfin
     * yesterday and finished on Plex today reads as watched.
     */
    fun withNewestState(card: PlexItem, group: List<PlexItem>): PlexItem {
        val newest = newest(group) ?: return card
        if (newest === card) return card
        return card.copy(
            viewOffsetMs = newest.viewOffsetMs,
            viewCount = newest.viewCount,
            viewedLeafCount = if (card.leafCount != null && newest.leafCount == card.leafCount) newest.viewedLeafCount else card.viewedLeafCount,
            lastViewedAt = newest.lastViewedAt
        )
    }

    /**
     * A merged show's season on the page's server, each episode showing the state of whichever copy
     * (matched by season and episode number) was watched last; it still plays on the page's server.
     */
    fun newestEpisodeStates(page: List<PlexEpisode>, others: List<List<PlexEpisode>>): List<PlexEpisode> = page.map { ep ->
        val same = others.mapNotNull { list -> list.firstOrNull { it.episodeIndex == ep.episodeIndex && it.seasonIndex == ep.seasonIndex && ep.episodeIndex != null } }
        val newest = (listOf(ep) + same).filter { (it.lastViewedAt ?: 0L) > 0L }.maxByOrNull { it.lastViewedAt ?: 0L }
        if (newest == null || newest === ep) ep
        else ep.copy(isWatched = newest.isWatched, viewOffsetMs = newest.viewOffsetMs, lastViewedAt = newest.lastViewedAt)
    }

    /** Every copy of a (possibly merged) card, the card itself first. */
    fun allCopies(card: PlexItem): List<PlexItem> = listOf(card.copy(copies = emptyList())) + card.copies
}
