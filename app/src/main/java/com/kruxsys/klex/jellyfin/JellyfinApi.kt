package com.kruxsys.klex.jellyfin

import android.util.Log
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
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Jellyfin behind the same calls the screens make on Plex ([LibraryApi]), mapped by [JellyfinParser].
 * Blocking; callers use Dispatchers.IO. `serverBaseUrl` / `serverToken` are the Jellyfin [com.kruxsys.klex.PlexServer]'s
 * address and token; [userId] is the signed-in Jellyfin user. Every route is one 10.10, 10.11 and 12.x
 * all have (no legacy `/Users/{id}/…` ones).
 */
class JellyfinApi(
    private val userId: String,
    private val client: JellyfinClient
) : LibraryApi {

    private val sectionTypes = ConcurrentHashMap<String, String>()

    // ------------------------------------------------------------------ servers / libraries

    /** The user's movie and TV libraries, as sections (remembered so a section's type is known later). */
    fun fetchSections(baseUrl: String, token: String): List<PlexSection> {
        val sections = JellyfinParser.sections(JellyfinHttp.get(baseUrl, "/UserViews?userId=${enc(userId)}", client, token))
        sections.forEach { sectionTypes[it.key] = it.type }
        return sections
    }

    private fun sectionType(baseUrl: String, token: String, key: String): String =
        sectionTypes[key] ?: run { runCatching { fetchSections(baseUrl, token) }; sectionTypes[key] ?: "movie" }

    override fun fetchSectionItemsPaged(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int,
        query: LibraryQuery
    ): PlexPage<PlexItem> {
        val path = JellyfinQuery.libraryPage(userId, sectionKey, sectionType(serverBaseUrl, serverToken, sectionKey), start, size, query)
        val reply = JellyfinHttp.get(serverBaseUrl, path, client, serverToken)
        return PlexPage(totalSize = JellyfinParser.total(reply), items = JellyfinParser.items(reply))
    }

    override fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String): List<PlexGenre> =
        JellyfinParser.genres(
            JellyfinHttp.get(serverBaseUrl, "/Genres?userId=${enc(userId)}&ParentId=${enc(sectionKey)}&SortBy=SortName", client, serverToken)
        )

    override fun findStartForLetter(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        letter: String,
        pageSize: Int,
        query: LibraryQuery
    ): Int {
        val path = JellyfinQuery.letterCount(userId, sectionKey, sectionType(serverBaseUrl, serverToken, sectionKey), letter, query) ?: return 0
        return JellyfinParser.total(JellyfinHttp.get(serverBaseUrl, path, client, serverToken))
    }

    // ------------------------------------------------------------------ hubs

    /** Home: Continue Watching, Next Up, then the newest titles of each library. */
    override fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int): List<PlexHub> {
        val hubs = mutableListOf<PlexHub>()
        hub(serverBaseUrl, serverToken, "jf.continue", JellyfinQuery.HUB_RESUME, "Continue Watching", count)?.let(hubs::add)
        hub(serverBaseUrl, serverToken, "jf.nextup", JellyfinQuery.HUB_NEXT_UP, "Next Up", count)?.let(hubs::add)
        val sections = runCatching { fetchSections(serverBaseUrl, serverToken) }.getOrElse { emptyList() }
        for (s in sections) latest(serverBaseUrl, serverToken, s, count)?.let(hubs::add)
        return hubs
    }

    /** A library's rows: Continue Watching in it, then Recently Added. */
    override fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int): List<PlexHub> {
        val section = PlexSection(sectionKey, "", sectionType(serverBaseUrl, serverToken, sectionKey))
        return listOfNotNull(
            hub(serverBaseUrl, serverToken, "jf.continue.$sectionKey", JellyfinQuery.resumeHub(section), "Continue Watching", count),
            latest(serverBaseUrl, serverToken, section, count, title = "Recently Added")
        )
    }

    override fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int): List<PlexItem> =
        fetchHubItems(serverBaseUrl, serverToken, JellyfinQuery.HUB_RESUME, 0, size).items

    override fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int): PlexPage<PlexItem> {
        val path = JellyfinQuery.hubRequest(userId, hubKey, start, size) ?: return PlexPage(0, emptyList())
        val reply = JellyfinHttp.get(serverBaseUrl, path, client, serverToken)
        return PlexPage(totalSize = JellyfinParser.total(reply), items = JellyfinParser.items(reply))
    }

    /**
     * A row. [identifier] reads like Plex's hub identifiers ("…continue…", "…recentlyadded…"), which the
     * screens match on; [key] is what "See all" pages through ([fetchHubItems]).
     */
    private fun hub(baseUrl: String, token: String, identifier: String, key: String, title: String, count: Int): PlexHub? = try {
        val page = fetchHubItems(baseUrl, token, key, 0, count)
        page.items.takeIf { it.isNotEmpty() }?.let { PlexHub(identifier, key, title, it.first().type, page.totalSize > it.size, it) }
    } catch (e: Exception) {
        Log.w(TAG, "Row \"$title\" failed: ${e.message}")
        null
    }

    /** `/Items/Latest` (new episodes grouped under their show), with "See all" as the library by date. */
    private fun latest(baseUrl: String, token: String, section: PlexSection, count: Int, title: String? = null): PlexHub? = try {
        val reply = JellyfinHttp.get(
            baseUrl,
            "/Items/Latest?userId=${enc(userId)}&ParentId=${enc(section.key)}&Limit=$count&Fields=${JellyfinParser.ITEM_FIELDS}",
            client, token
        )
        val items = JellyfinParser.items(reply)
        val key = JellyfinQuery.latestHub(section)
        items.takeIf { it.isNotEmpty() }?.let {
            PlexHub("jf.recentlyadded.${section.key}", key, title ?: "Recently Added in ${section.title}", it.first().type, it.size >= count, it)
        }
    } catch (e: Exception) {
        Log.w(TAG, "Latest row for ${section.key} failed: ${e.message}")
        null
    }

    // ------------------------------------------------------------------ search / shows

    override fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int): List<PlexItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val path = "/Items?userId=${enc(userId)}&searchTerm=${enc(q)}&Recursive=true&IncludeItemTypes=Movie,Series,Episode" +
                "&Limit=$limit&Fields=${JellyfinParser.ITEM_FIELDS}"
        return JellyfinParser.items(JellyfinHttp.get(serverBaseUrl, path, client, serverToken)).distinctBy { it.ratingKey }
    }

    override fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexSeason> =
        JellyfinParser.seasons(
            JellyfinHttp.get(serverBaseUrl, "/Shows/${enc(showRatingKey)}/Seasons?userId=${enc(userId)}&Fields=ChildCount,RecursiveItemCount", client, serverToken)
        )

    override fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String): List<PlexEpisode> {
        // /Shows/{id}/Episodes wants the show; a season's ParentId is its show.
        val season = JellyfinHttp.obj(JellyfinHttp.get(serverBaseUrl, "/Items/${enc(seasonRatingKey)}?userId=${enc(userId)}", client, serverToken))
        val showId = season.str("SeriesId") ?: season.str("ParentId") ?: return emptyList()
        return JellyfinParser.episodes(
            JellyfinHttp.get(
                serverBaseUrl,
                "/Shows/${enc(showId)}/Episodes?userId=${enc(userId)}&seasonId=${enc(seasonRatingKey)}&Fields=Overview",
                client, serverToken
            )
        )
    }

    override fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexItem> =
        JellyfinParser.items(
            JellyfinHttp.get(serverBaseUrl, "/Shows/${enc(showRatingKey)}/Episodes?userId=${enc(userId)}&Fields=Overview", client, serverToken)
        ).filter { it.type == "episode" }

    // ------------------------------------------------------------------ details

    override fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexDetails {
        val o = JellyfinHttp.obj(JellyfinHttp.get(serverBaseUrl, "/Items/${enc(ratingKey)}?userId=${enc(userId)}", client, serverToken))
        return JellyfinParser.details(o) ?: throw IllegalStateException("Not a movie or show")
    }

    /** Extras and trailers aren't offered with Jellyfin (the Details rows stay hidden). */
    override fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexExtra> = emptyList()

    /** One "More like this" row from `/Items/{id}/Similar`. */
    override fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexHub> {
        val items = JellyfinParser.items(
            JellyfinHttp.get(serverBaseUrl, "/Items/${enc(ratingKey)}/Similar?userId=${enc(userId)}&Limit=20&Fields=${JellyfinParser.ITEM_FIELDS}", client, serverToken)
        )
        if (items.isEmpty()) return emptyList()
        return listOf(PlexHub("jf:similar", null, "More like this", items.first().type, false, items))
    }

    /** A person's titles in one library ([actorId] = the person's Jellyfin id). */
    override fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int): List<PlexItem> {
        val path = "/Items?userId=${enc(userId)}&ParentId=${enc(sectionId)}&Recursive=true&PersonIds=${enc(actorId)}" +
                "&IncludeItemTypes=Movie,Series&SortBy=ProductionYear,SortName&SortOrder=Descending&Limit=$size&Fields=${JellyfinParser.ITEM_FIELDS}"
        return JellyfinParser.items(JellyfinHttp.get(serverBaseUrl, path, client, serverToken))
    }

    override fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean) {
        val path = "/UserPlayedItems/${enc(ratingKey)}?userId=${enc(userId)}"
        if (watched) JellyfinHttp.post(serverBaseUrl, path, client, serverToken) else JellyfinHttp.delete(serverBaseUrl, path, client, serverToken)
    }

    // ------------------------------------------------------------------ playback

    override fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta {
        val o = JellyfinHttp.obj(
            JellyfinHttp.get(serverBaseUrl, "/Items/${enc(ratingKey)}?userId=${enc(userId)}&Fields=${JellyfinParser.DETAIL_FIELDS}", client, serverToken)
        )
        // Skip Intro / Credits when the server has segments (a plugin makes them); none is normal.
        val segments = try {
            JellyfinHttp.get(serverBaseUrl, "/MediaSegments/${enc(ratingKey)}?includeSegmentTypes=Intro&includeSegmentTypes=Outro", client, serverToken) as? JSONObject
        } catch (e: Exception) {
            Log.i(TAG, "No media segments for $ratingKey: ${e.message}")
            null
        }
        return JellyfinParser.playbackMeta(o, segments)
    }

    /** `POST /Items/{id}/PlaybackInfo`. */
    fun playbackInfo(baseUrl: String, token: String, itemId: String, body: JSONObject): JSONObject =
        JellyfinHttp.obj(JellyfinHttp.post(baseUrl, "/Items/${enc(itemId)}/PlaybackInfo?userId=${enc(userId)}", client, token, body))

    /** `/Sessions/Playing` (start), `/Progress`, `/Stopped`. */
    fun report(baseUrl: String, token: String, kind: ReportKind, body: JSONObject) {
        JellyfinHttp.post(baseUrl, kind.path, client, token, body)
    }

    /** Ends a conversion on the server (no-op when there is none). */
    fun stopEncoding(baseUrl: String, token: String, playSessionId: String) {
        JellyfinHttp.delete(baseUrl, "/Videos/ActiveEncodings?deviceId=${enc(client.deviceId)}&playSessionId=${enc(playSessionId)}", client, token)
    }

    enum class ReportKind(val path: String) { START("/Sessions/Playing"), PROGRESS("/Sessions/Playing/Progress"), STOPPED("/Sessions/Playing/Stopped") }

    private fun enc(v: String) = JellyfinQuery.enc(v)

    companion object {
        private const val TAG = "JellyfinApi"
    }
}
