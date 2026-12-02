package com.kruxsys.klex

import com.kruxsys.klex.PlexApi.PlexPage

/**
 * What the screens, the player and the room client read from a media server: [PlexApi] for Plex,
 * [com.kruxsys.klex.jellyfin.JellyfinApi] for Jellyfin, both mapped into the same Plex-shaped models so
 * the UI is shared. Blocking; callers use Dispatchers.IO. `serverBaseUrl` / `serverToken` are the
 * current [PlexServer]'s `baseUrl` / `accessToken`. Plex-only calls (servers, connection race, part
 * stream selection, downloads' raw metadata) stay on [PlexApi].
 */
interface LibraryApi {
    fun fetchSectionItemsPaged(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int,
        query: LibraryQuery = LibraryQuery()
    ): PlexPage<PlexItem>

    fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String): List<PlexGenre>
    fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int = 20): List<PlexHub>
    fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int = 20): List<PlexHub>
    fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int = 30): List<PlexItem>
    fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int): PlexPage<PlexItem>
    fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int = 40): List<PlexItem>
    fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexSeason>
    fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String): List<PlexEpisode>
    fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexItem>

    /** Absolute start offset of [letter] ("A".."Z" or "#") in a title-sorted library. */
    fun findStartForLetter(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        letter: String,
        pageSize: Int = 120,
        query: LibraryQuery = LibraryQuery()
    ): Int

    fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta
    fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean)
    fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexDetails
    fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexExtra>
    fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexHub>
    fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int = 60): List<PlexItem>
}
