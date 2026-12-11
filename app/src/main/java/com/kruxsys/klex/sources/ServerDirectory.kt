package com.kruxsys.klex.sources

import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexServer

/**
 * Every server signed in right now, by [PlexServer.clientIdentifier], for code that has an item but no
 * server at hand (cards loading their artwork, a merged row's copies). Kept current by the activity; a
 * server's latest working address wins.
 */
object ServerDirectory {
    @Volatile private var servers: Map<String, PlexServer> = emptyMap()

    fun update(list: List<PlexServer>) {
        servers = list.associateBy { it.clientIdentifier }
    }

    operator fun get(id: String?): PlexServer? = id?.let { servers[it] }

    fun all(): Collection<PlexServer> = servers.values

    /** The server [item] came from, else [fallback] (an item from before 2.7.0's stamping, or a Seerr card). */
    fun forItem(item: PlexItem?, fallback: PlexServer?): PlexServer? = this[item?.serverId] ?: fallback
}
