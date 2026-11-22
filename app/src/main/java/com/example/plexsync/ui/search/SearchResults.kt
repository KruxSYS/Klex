package com.example.plexsync.ui.search

import com.example.plexsync.PlexItem

/**
 * Search results in two groups: movies, shows and everything else first, then episodes.
 * ✅ Plex's order mixed them: "one piece" gave the shows followed by dozens of episodes carrying the
 * show's poster, which buried the movies and couldn't be told apart. Plex's order is kept inside each group.
 */
object SearchResults {

    data class Grouped(val titles: List<PlexItem>, val episodes: List<PlexItem>)

    fun group(items: List<PlexItem>): Grouped {
        val (episodes, titles) = items.partition { it.type == "episode" }
        return Grouped(titles, episodes)
    }
}
