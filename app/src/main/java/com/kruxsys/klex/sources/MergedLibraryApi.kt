package com.kruxsys.klex.sources

import android.util.Log
import com.kruxsys.klex.Backend
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexApi.PlexPage
import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexExtra
import com.kruxsys.klex.PlexGenre
import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexSection
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.merge.MediaMerge
import com.kruxsys.klex.merge.MergedLibrary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The merged "Movies" and "TV Shows" libraries (2.7.0), behind the same [LibraryApi] calls the library
 * screen makes on a real server, so paging, the Sort / filter / Genre chips, A–Z and the hub rows work
 * unchanged. Its server is [SERVER] (`klex-merged://`, routed here by [SourceRouter]); its sections are
 * `movie` and `show`. The first call reads every same-type library of every loaded source in parallel
 * (each within [SOURCE_TIMEOUT_MS]; one that fails is left out and named through [onSourceFailed]),
 * merges the copies ([MediaMerge]) and keeps the list for [CACHE_MS]. Items keep their own servers.
 */
class MergedLibraryApi(
    private val real: LibraryApi,
    /** Every loaded source's (server, library), in source order. */
    private val libraries: () -> List<Pair<PlexServer, PlexSection>>,
    /** Which copy a merged card shows ([com.kruxsys.klex.merge.CopyChooser]). */
    private val pick: (List<PlexItem>) -> PlexItem,
    private val onSourceFailed: (List<String>) -> Unit = {}
) : LibraryApi {

    private class Loaded(val items: List<PlexItem>, val at: Long)

    private val cache = HashMap<String, Loaded>()
    private val locks = HashMap<String, Any>()

    /** Forget what was read (a source came or went, something was played or marked). */
    @Synchronized
    fun invalidate() {
        cache.clear()
    }

    private fun lockFor(key: String): Any = synchronized(locks) { locks.getOrPut(key) { Any() } }

    /** Every title of [type] (filtered to [genre] by name), merged. Blocking (Dispatchers.IO). */
    private fun all(type: String, genre: String?): List<PlexItem> {
        val key = "$type|${genre.orEmpty()}"
        synchronized(this) { cache[key]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }?.let { return it.items } }
        synchronized(lockFor(key)) {
            synchronized(this) { cache[key]?.takeIf { System.currentTimeMillis() - it.at < CACHE_MS }?.let { return it.items } }
            val libs = libraries().filter { it.second.type == type }
            val failed = java.util.Collections.synchronizedList(mutableListOf<String>())
            val perLibrary = runBlocking(Dispatchers.IO) {
                libs.map { (server, section) ->
                    async {
                        val got = withTimeoutOrNull(SOURCE_TIMEOUT_MS) {
                            runCatching { readLibrary(server, section, genre) }
                                .onFailure { Log.w(TAG, "Merged $type: ${server.name} failed: ${it.message}") }
                                .getOrNull()
                        }
                        if (got == null) failed.add(server.name)
                        got.orEmpty()
                    }
                }.awaitAll()
            }
            if (failed.isNotEmpty()) onSourceFailed(failed.distinct())
            val merged = MediaMerge.merge(perLibrary.flatten().take(MergedLibrary.MAX_ITEMS * 2), pick).take(MergedLibrary.MAX_ITEMS)
            synchronized(this) { cache[key] = Loaded(merged, System.currentTimeMillis()) }
            return merged
        }
    }

    /** One library, page by page; with a genre, that library's own genre of the same name (none: nothing). */
    private fun readLibrary(server: PlexServer, section: PlexSection, genre: String?): List<PlexItem> {
        val genreId = if (genre == null) null else
            real.fetchGenres(server.baseUrl, server.accessToken, section.key).firstOrNull { it.title.equals(genre, ignoreCase = true) }?.id
                ?: return emptyList()
        val query = LibraryQuery(genreId = genreId)
        val out = ArrayList<PlexItem>()
        var start = 0
        while (out.size < MergedLibrary.MAX_ITEMS) {
            val page = real.fetchSectionItemsPaged(server.baseUrl, server.accessToken, section.key, start, PAGE, query)
            out += page.items.map { if (it.serverId == null) it.copy(serverId = server.clientIdentifier) else it }
            start += page.items.size
            if (page.items.isEmpty() || start >= page.totalSize) break
        }
        return out
    }

    override fun fetchSectionItemsPaged(serverBaseUrl: String, serverToken: String, sectionKey: String, start: Int, size: Int, query: LibraryQuery): PlexPage<PlexItem> {
        val list = MergedLibrary.apply(all(sectionKey, query.genreId), query)
        val from = start.coerceIn(0, list.size)
        return PlexPage(list.size, list.subList(from, (from + size).coerceAtMost(list.size)))
    }

    /** Genres of every source's libraries of this type, by name (the id is the name). */
    override fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String): List<PlexGenre> = runBlocking(Dispatchers.IO) {
        libraries().filter { it.second.type == sectionKey }.map { (server, section) ->
            async { withTimeoutOrNull(SOURCE_TIMEOUT_MS) { runCatching { real.fetchGenres(server.baseUrl, server.accessToken, section.key) }.getOrNull() }.orEmpty() }
        }.awaitAll().flatten().map { it.title.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }.sortedBy { it.lowercase() }.map { PlexGenre(it, it) }
    }

    override fun findStartForLetter(serverBaseUrl: String, serverToken: String, sectionKey: String, letter: String, pageSize: Int, query: LibraryQuery): Int =
        MergedLibrary.letterStart(MergedLibrary.apply(all(sectionKey, query.genreId), query), letter)

    /** The library's rows: Continue Watching (movies), Recently Added. */
    override fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int): List<PlexHub> {
        val items = all(sectionKey, null)
        return listOfNotNull(
            MergedLibrary.continueWatching(items, count).takeIf { sectionKey == "movie" && it.isNotEmpty() }
                ?.let { PlexHub("merged.continue.$sectionKey", null, "Continue Watching", sectionKey, false, it) },
            MergedLibrary.recentlyAdded(items, count).takeIf { it.isNotEmpty() }
                ?.let { PlexHub("merged.recentlyadded.$sectionKey", HUB_RECENT + sectionKey, "Recently Added", sectionKey, items.size > count, it) }
        )
    }

    override fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int): PlexPage<PlexItem> {
        val type = hubKey.removePrefix(HUB_RECENT).takeIf { hubKey.startsWith(HUB_RECENT) } ?: return PlexPage(0, emptyList())
        val list = MergedLibrary.recentlyAdded(all(type, null), MergedLibrary.MAX_ITEMS)
        val from = start.coerceIn(0, list.size)
        return PlexPage(list.size, list.subList(from, (from + size).coerceAtMost(list.size)))
    }

    // Everything else is asked of an item's own server, never of the merged library.
    override fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int) = emptyList<PlexHub>()
    override fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int) = emptyList<PlexItem>()
    override fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int) = emptyList<PlexItem>()
    override fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String) = emptyList<PlexSeason>()
    override fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String) = emptyList<PlexEpisode>()
    override fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String) = emptyList<PlexItem>()
    override fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta = throw UnsupportedOperationException("merged library")
    override fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean) = Unit
    override fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexDetails = throw UnsupportedOperationException("merged library")
    override fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String) = emptyList<PlexExtra>()
    override fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String) = emptyList<PlexHub>()
    override fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int) = emptyList<PlexItem>()

    companion object {
        private const val TAG = "KlexMerged"
        private const val PAGE = 500
        const val SOURCE_TIMEOUT_MS = 30_000L
        private const val CACHE_MS = 5 * 60_000L
        private const val HUB_RECENT = "merged:recent:"

        const val SERVER_ID = "klex-merged"

        /** The merged libraries' server (never a real one: no token, its address routed to this api). */
        val SERVER = PlexServer(
            name = "All sources",
            clientIdentifier = SERVER_ID,
            baseUrl = "klex-merged://all",
            candidates = emptyList(),
            accessToken = "",
            kind = Backend.PLEX
        )

        fun section(type: String) = PlexSection(key = type, title = if (type == "show") "TV Shows" else "Movies", type = type, serverId = SERVER_ID)
    }
}
