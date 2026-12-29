package com.kruxsys.klex.sources

import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexApi.PlexPage
import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexExtra
import com.kruxsys.klex.PlexGenre
import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.jellyfin.JellyfinApi
import java.util.concurrent.ConcurrentHashMap

/**
 * The one [LibraryApi] the screens, the player, next-episode lookups and the room client are given while
 * several sources are signed in (2.7.0). Every call already names its server by `serverBaseUrl`, so the
 * router hands it to that server's api (Plex, Jellyfin or Emby) and stamps what comes back with the
 * server's [PlexServer.clientIdentifier] ([PlexItem.serverId]): a card then opens and plays on its own
 * server. An address it doesn't know (a Plex server reached at another of its addresses) goes to [plex].
 */
class SourceRouter : LibraryApi {

    private class Entry(val server: PlexServer, val api: LibraryApi)

    private val byBase = ConcurrentHashMap<String, Entry>()

    /** The Plex account's api (null without a Plex source), and the Plex server it is browsing. */
    @Volatile var plex: LibraryApi? = null
    @Volatile var plexServerId: String? = null

    /** [server] is served by [api] at its current address (replacing what was known for that server). */
    fun register(server: PlexServer, api: LibraryApi) {
        byBase.entries.removeIf { it.value.server.clientIdentifier == server.clientIdentifier }
        byBase[key(server.baseUrl)] = Entry(server, api)
        if (server.isPlex && server.clientIdentifier != MergedLibraryApi.SERVER_ID) plexServerId = server.clientIdentifier
    }

    fun unregister(clientIdentifier: String) {
        byBase.entries.removeIf { it.value.server.clientIdentifier == clientIdentifier }
    }

    /** The api for [server] (by its id, so a changed address still finds it); null when unknown. */
    fun apiFor(server: PlexServer): LibraryApi? =
        byBase.values.firstOrNull { it.server.clientIdentifier == server.clientIdentifier }?.api ?: if (server.isPlex) plex else null

    /** Jellyfin's / Emby's api for [server] (PlaybackInfo, reports); null for Plex. */
    fun mediaBrowserApi(server: PlexServer): JellyfinApi? = apiFor(server) as? JellyfinApi

    /** Plex's own api for [server], for the calls only Plex has; null for Jellyfin / Emby. */
    fun plexApi(server: PlexServer): PlexApi? = apiFor(server) as? PlexApi

    private fun key(baseUrl: String) = baseUrl.trim().trimEnd('/').lowercase()

    private fun route(baseUrl: String): Pair<LibraryApi, String?> {
        byBase[key(baseUrl)]?.let { return it.api to it.server.clientIdentifier }
        val p = plex ?: byBase.values.firstOrNull()?.api ?: error("No media server is signed in")
        return p to plexServerId
    }

    /** Only items that don't know their server yet (a merged list's items keep their own). */
    private fun PlexItem.stamp(id: String?): PlexItem = if (id == null || serverId != null) this else copy(serverId = id)
    private fun List<PlexItem>.stamp(id: String?) = map { it.stamp(id) }
    private fun PlexPage<PlexItem>.stamp(id: String?) = PlexPage(totalSize, items.stamp(id))
    private fun List<PlexHub>.stampHubs(id: String?) = map { it.copy(items = it.items.stamp(id)) }

    override fun fetchSectionItemsPaged(serverBaseUrl: String, serverToken: String, sectionKey: String, start: Int, size: Int, query: LibraryQuery) =
        route(serverBaseUrl).let { (a, id) -> a.fetchSectionItemsPaged(serverBaseUrl, serverToken, sectionKey, start, size, query).stamp(id) }

    override fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String): List<PlexGenre> =
        route(serverBaseUrl).first.fetchGenres(serverBaseUrl, serverToken, sectionKey)

    override fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int) =
        route(serverBaseUrl).let { (a, id) -> a.fetchHomeHubs(serverBaseUrl, serverToken, count).stampHubs(id) }

    override fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int) =
        route(serverBaseUrl).let { (a, id) -> a.fetchSectionHubs(serverBaseUrl, serverToken, sectionKey, count).stampHubs(id) }

    override fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int) =
        route(serverBaseUrl).let { (a, id) -> a.fetchContinueWatching(serverBaseUrl, serverToken, size).stamp(id) }

    override fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int) =
        route(serverBaseUrl).let { (a, id) -> a.fetchHubItems(serverBaseUrl, serverToken, hubKey, start, size).stamp(id) }

    override fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int) =
        route(serverBaseUrl).let { (a, id) -> a.search(serverBaseUrl, serverToken, query, limit).stamp(id) }

    override fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexSeason> =
        route(serverBaseUrl).first.fetchSeasons(serverBaseUrl, serverToken, showRatingKey)

    override fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String): List<PlexEpisode> =
        route(serverBaseUrl).first.fetchEpisodes(serverBaseUrl, serverToken, seasonRatingKey)

    override fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String) =
        route(serverBaseUrl).let { (a, id) -> a.fetchShowEpisodes(serverBaseUrl, serverToken, showRatingKey).stamp(id) }

    override fun findStartForLetter(serverBaseUrl: String, serverToken: String, sectionKey: String, letter: String, pageSize: Int, query: LibraryQuery): Int =
        route(serverBaseUrl).first.findStartForLetter(serverBaseUrl, serverToken, sectionKey, letter, pageSize, query)

    override fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta =
        route(serverBaseUrl).first.fetchPlaybackMeta(serverBaseUrl, serverToken, ratingKey)

    override fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean) =
        route(serverBaseUrl).first.setWatched(serverBaseUrl, serverToken, ratingKey, watched)

    override fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexDetails =
        route(serverBaseUrl).let { (a, id) -> a.fetchDetails(serverBaseUrl, serverToken, ratingKey).let { d -> d.copy(related = d.related.stampHubs(id)) } }

    override fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexExtra> =
        route(serverBaseUrl).first.fetchExtras(serverBaseUrl, serverToken, ratingKey)

    override fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String) =
        route(serverBaseUrl).let { (a, id) -> a.fetchRelated(serverBaseUrl, serverToken, ratingKey).stampHubs(id) }

    override fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int) =
        route(serverBaseUrl).let { (a, id) -> a.fetchActorItems(serverBaseUrl, serverToken, sectionId, actorId, size).stamp(id) }
}

/**
 * Plex's own api for [server] behind this [LibraryApi]; null when the server isn't Plex.
 * ✅ Never cast a [LibraryApi] to [PlexApi]: since 2.7.0 the screens and the player hold a [SourceRouter],
 * so the cast is always null. That stopped every download from 2.7.0 to 2.7.2 without a compile error.
 */
fun LibraryApi.plexApiFor(server: PlexServer): PlexApi? =
    if (this is SourceRouter) plexApi(server) else this as? PlexApi
