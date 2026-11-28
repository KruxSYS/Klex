package com.kruxsys.klex

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Synchronous Plex client (OkHttp + XML DOM). Callers are responsible for Dispatchers.IO.
 * Endpoints for browsing mirror service/web/player/js/plex-api.js (the web player, once PlexSyncElements/webui).
 */
class PlexApi(
    private val token: String,
    private val clientId: String // PlexClientId.get(context): one stable identity for every Plex request
) {
    companion object {
        private const val TAG_RES = "PlexResources"

        // Shared small pool for parallel probes (identity/sections fallback).
        // Keep it small to avoid hammering the network / Plex.
        private val PROBE_EXEC = Executors.newFixedThreadPool(6)

        // Outer per-server tasks in fetchServers. Separate from PROBE_EXEC: those tasks wait on
        // probes, and sharing one pool could starve it of threads to run the probes on.
        private val SERVER_EXEC = Executors.newFixedThreadPool(4)

        private val SEARCHABLE_TYPES = setOf("movie", "show", "season", "episode")
    }

    private val http: OkHttpClient get() = PlexHttp.client

    data class PlexPage<T>(
        val totalSize: Int,
        val items: List<T>
    )

    class HttpStatusException(val code: Int, msg: String) : RuntimeException(msg)

    private fun getXml(url: String, tokenOverride: String? = null): Element {
        val useToken = tokenOverride ?: token

        val req = Request.Builder()
            .url(url)
            .plexHeaders(useToken, clientId)
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, "HTTP ${resp.code} for $url")
            }

            val body = resp.body?.bytes() ?: throw RuntimeException("Empty body for $url")

            val doc = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(body))

            return doc.documentElement
        }
    }

    private fun isConnectionReachable(baseUrl: String, serverToken: String): Boolean {
        return try {
            val url = baseUrl.trimEnd('/') + "/identity"
            val req = Request.Builder()
                .url(url)
                .header("X-Plex-Token", serverToken)
                .build()

            PlexHttp.probeClient.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    // =====================================================================================
    // Servers and sections
    // =====================================================================================

    /**
     * Parallel probe: pick first reachable candidate (keeps original priority ordering but probes concurrently).
     * If none respond reachable within the probe window, returns first candidate (or null if empty).
     */
    private fun selectBestCandidateParallel(
        candidates: List<String>,
        serverToken: String
    ): String? {
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]

        val ecs = ExecutorCompletionService<String?>(PROBE_EXEC)

        // Submit in priority order, but whichever returns first "wins".
        for (c in candidates) {
            ecs.submit(Callable {
                if (isConnectionReachable(c, serverToken)) c else null
            })
        }

        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(5) // overall budget
        var remaining = candidates.size

        while (remaining > 0) {
            val leftNs = deadlineNs - System.nanoTime()
            if (leftNs <= 0) break

            val fut = ecs.poll(leftNs, TimeUnit.NANOSECONDS) ?: break
            remaining--

            try {
                val ok = fut.get()
                if (ok != null) return ok // "Best reachable" found quickly
            } catch (_: Exception) {
                // ignore and keep waiting
            }
        }

        // Fallback: just return first in priority list
        return candidates.firstOrNull()
    }

    /**
     * Parallel fallback: try /library/sections across candidates in parallel and return first success.
     */
    fun fetchSectionsWithFallback(server: PlexServer): Pair<PlexServer, List<PlexSection>> {
        var lastErr: Throwable? = null
        // Current baseUrl first: it's the connection most recently proven to work.
        val candidates = (listOf(server.baseUrl) + server.candidates).distinct()
        if (candidates.isEmpty()) throw RuntimeException("No candidates on server ${server.name}")

        val ecs = ExecutorCompletionService<Pair<String, List<PlexSection>>>(PROBE_EXEC)

        for (base in candidates) {
            ecs.submit(Callable {
                val sections = fetchSections(base, server.accessToken)
                base to sections
            })
        }

        val deadlineNs = System.nanoTime() + TimeUnit.SECONDS.toNanos(10) // overall budget
        var remaining = candidates.size

        while (remaining > 0) {
            val leftNs = deadlineNs - System.nanoTime()
            if (leftNs <= 0) break

            val fut = ecs.poll(leftNs, TimeUnit.NANOSECONDS) ?: break
            remaining--

            try {
                val (base, sections) = fut.get()
                return server.copy(baseUrl = base) to sections
            } catch (t: Throwable) {
                // Keep trying the others (auth or network issues; the rest are already in flight).
                lastErr = t
            }
        }

        throw lastErr ?: RuntimeException("No candidates worked")
    }

    /**
     * Discover servers (Resources). Requires the plex.tv account token.
     * Candidate /identity probes run in parallel, and all servers are probed at once.
     */
    fun fetchServers(): List<PlexServer> {
        val root = getXml("https://plex.tv/api/resources?includeHttps=1&includeRelay=1")
        val devices = root.getElementsByTagName("Device")

        data class Found(val name: String, val cid: String, val token: String, val candidates: List<String>)
        val found = mutableListOf<Found>()

        for (i in 0 until devices.length) {
            val d = devices.item(i) as? Element ?: continue

            val provides = d.getAttribute("provides") ?: ""
            if (!provides.contains("server")) continue

            val name = d.getAttribute("name")
            val cid = d.getAttribute("clientIdentifier")

            // ✅ per-server token (needed for shared/remote servers)
            val accessToken = d.getAttribute("accessToken")?.takeIf { it.isNotBlank() } ?: token

            Log.d(TAG_RES, "----- Device $i : $name -----")
            Log.d(TAG_RES, "accessTokenLen=${accessToken.length}")

            val conns = d.getElementsByTagName("Connection")
            val ordered = mutableListOf<String>()

            for (j in 0 until conns.length) {
                val c = conns.item(j) as? Element ?: continue

                val uri = c.getAttribute("uri")
                val protocol = c.getAttribute("protocol")
                val local = c.getAttribute("local")

                if (uri.isBlank()) continue
                // ✅ Cleartext is allowed app-wide now (self-hosted Seerr/Tautulli on http). Plex's plain-http
                // connections were always refused before that, so skip them: the token stays on https.
                if (uri.startsWith("http://", ignoreCase = true)) continue

                Log.d(TAG_RES, "Conn #$j uri=$uri protocol=$protocol local=$local")

                if (local == "1") ordered.add(0, uri) else ordered.add(uri)
            }

            found.add(Found(name, cid, accessToken, ordered.distinct()))
        }

        // ✅ Probe every server at once (each probe already races its own candidates), so one slow
        // or dead server no longer delays the rest by its whole probe budget.
        val futures = found.map { f ->
            SERVER_EXEC.submit(Callable {
                selectBestCandidateParallel(f.candidates, f.token)?.let { url ->
                    PlexServer(
                        name = f.name,
                        clientIdentifier = f.cid,
                        baseUrl = url,
                        candidates = f.candidates,
                        accessToken = f.token
                    )
                }
            })
        }
        val servers = futures.mapNotNull { fut ->
            try {
                fut.get(8, TimeUnit.SECONDS)
            } catch (_: Exception) {
                fut.cancel(true)
                null
            }
        }

        Log.d(TAG_RES, "===== FINAL SERVER LIST (${servers.size}) =====")
        servers.forEach { s ->
            Log.d(TAG_RES, "${s.name} -> ${s.baseUrl} (tokenLen=${s.accessToken.length})")
        }

        return servers
    }

    fun fetchSections(serverBaseUrl: String, serverToken: String): List<PlexSection> {
        val root = getXml("$serverBaseUrl/library/sections", tokenOverride = serverToken)
        val dirs = root.getElementsByTagName("Directory")

        val out = mutableListOf<PlexSection>()
        for (i in 0 until dirs.length) {
            val e = dirs.item(i) as? Element ?: continue
            val type = e.getAttribute("type").orEmpty()

            // ✅ Ignore music libraries (type="artist")
            if (type == "artist") continue

            out.add(PlexSection(key = e.getAttribute("key"), title = e.getAttribute("title"), type = type))
        }
        return out
    }

    // =====================================================================================
    // Library browsing
    // =====================================================================================

    /** One page of a library, sorted and filtered server-side. */
    fun fetchSectionItemsPaged(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int,
        query: LibraryQuery = LibraryQuery()
    ): PlexPage<PlexItem> {
        val url = "$serverBaseUrl/library/sections/$sectionKey/all?${containerParams(start, size)}" +
                "&includeCollections=0&${query.toQueryString()}"
        val root = getXml(url, tokenOverride = serverToken)
        return PlexPage(totalSize = root.attrInt("totalSize") ?: 0, items = childItems(root))
    }

    /** Genres in a library, as values for LibraryQuery.genreId. */
    fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String): List<PlexGenre> {
        val root = getXml("$serverBaseUrl/library/sections/$sectionKey/genre", tokenOverride = serverToken)
        val dirs = root.getElementsByTagName("Directory")
        val genreParam = Regex("[?&]genre=([^&]+)")
        return (0 until dirs.length).mapNotNull { i ->
            val d = dirs.item(i) as? Element ?: return@mapNotNull null
            val raw = d.attr("key") ?: return@mapNotNull null
            val title = d.attr("title") ?: return@mapNotNull null
            // Older servers give a bare id, newer ones a full filter path.
            val id = genreParam.find(raw)?.groupValues?.get(1)?.let { URLDecoder.decode(it, "UTF-8") } ?: raw
            PlexGenre(id, title)
        }
    }

    /** Server-wide home hubs: On Deck, Recently Added per library, and so on. */
    fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int = 20): List<PlexHub> {
        val root = getXml(
            "$serverBaseUrl/hubs?count=$count&includeLibraryPlaylists=0&includeStations=0&includeRecentChannels=0",
            tokenOverride = serverToken
        )
        return parseHubs(root)
    }

    /** Hub rows for one library (Continue Watching, Recently Added, ...), as webui listSectionHubs. */
    fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int = 20): List<PlexHub> {
        val root = getXml(
            "$serverBaseUrl/hubs/sections/${enc(sectionKey)}?count=$count&includeLibraryPlaylists=0",
            tokenOverride = serverToken
        )
        return parseHubs(root)
    }

    /**
     * Continue Watching across every library. `/hubs/continueWatching/items` is what current Plex
     * apps use; older servers only have the home hub or the legacy On Deck list.
     */
    fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int = 30): List<PlexItem> {
        for (path in listOf("/hubs/continueWatching/items", "/hubs/home/continueWatching", "/library/onDeck")) {
            try {
                val root = getXml("$serverBaseUrl$path?${containerParams(0, size)}", tokenOverride = serverToken)
                val items = childItems(root).ifEmpty { parseHubs(root).firstOrNull()?.items.orEmpty() }
                if (items.isNotEmpty()) return items
            } catch (_: Exception) {
                // try the next endpoint
            }
        }
        return emptyList()
    }

    /** Items behind a hub's key (e.g. "/hubs/home/recentlyAdded?type=1"), paged. */
    fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int): PlexPage<PlexItem> {
        val sep = if (hubKey.contains('?')) '&' else '?'
        val root = getXml("$serverBaseUrl$hubKey$sep${containerParams(start, size)}", tokenOverride = serverToken)
        val items = childItems(root).ifEmpty { parseHubs(root).firstOrNull()?.items.orEmpty() }
        // Some hub endpoints omit totalSize; keep paging while pages come back full.
        val total = root.attrInt("totalSize") ?: if (items.size >= size) start + items.size + 1 else start + items.size
        return PlexPage(totalSize = total, items = items)
    }

    /**
     * Whole-library search: `/library/search` on current servers, the legacy `/search` otherwise.
     * Finds items that were never scrolled to.
     */
    fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int = 40): List<PlexItem> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()

        val root = try {
            getXml(
                "$serverBaseUrl/library/search?query=${enc(q)}&searchTypes=movies,tv&limit=$limit&includeCollections=0",
                tokenOverride = serverToken
            )
        } catch (e: HttpStatusException) {
            if (e.code != 400 && e.code != 404) throw e
            getXml("$serverBaseUrl/search?query=${enc(q)}&limit=$limit", tokenOverride = serverToken)
        }

        // Newer servers wrap each hit in a SearchResult; older ones list items directly.
        val results = root.getElementsByTagName("SearchResult")
        val items = if (results.length > 0) {
            (0 until results.length).mapNotNull { i -> (results.item(i) as? Element)?.let { childItems(it).firstOrNull() } }
        } else {
            childItems(root)
        }
        return items.filter { it.type in SEARCHABLE_TYPES }.distinctBy { it.ratingKey }
    }

    fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexSeason> {
        val root = getXml("$serverBaseUrl/library/metadata/$showRatingKey/children", tokenOverride = serverToken)
        val dirs = root.getElementsByTagName("Directory")

        val out = mutableListOf<PlexSeason>()
        for (i in 0 until dirs.length) {
            val e = dirs.item(i) as? Element ?: continue
            if (e.getAttribute("type") != "season") continue

            val ratingKey = e.attr("ratingKey") ?: continue
            out.add(
                PlexSeason(
                    ratingKey = ratingKey,
                    title = e.attr("title") ?: "Season",
                    index = e.attrInt("index"),
                    thumb = e.attr("thumb"),
                    leafCount = e.attrInt("leafCount"),
                    viewedLeafCount = e.attrInt("viewedLeafCount")
                )
            )
        }

        return out.sortedWith(compareBy<PlexSeason> { it.index ?: Int.MAX_VALUE }.thenBy { it.title })
    }

    fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String): List<PlexEpisode> {
        val root = getXml("$serverBaseUrl/library/metadata/$seasonRatingKey/children", tokenOverride = serverToken)
        val vids = root.getElementsByTagName("Video")

        val out = mutableListOf<PlexEpisode>()
        for (i in 0 until vids.length) {
            val e = vids.item(i) as? Element ?: continue
            if (e.getAttribute("type") != "episode") continue

            val ratingKey = e.attr("ratingKey") ?: continue
            val isWatched = (e.attrInt("viewCount") ?: 0) > 0 || (e.attrLong("viewedAt") ?: 0L) > 0L

            out.add(
                PlexEpisode(
                    ratingKey = ratingKey,
                    title = e.attr("title") ?: "Episode",
                    seasonIndex = e.attrInt("parentIndex"),
                    episodeIndex = e.attrInt("index"),
                    thumb = e.attr("thumb"),
                    isWatched = isWatched,
                    durationMs = e.attrLong("duration"),
                    viewOffsetMs = e.attrLong("viewOffset") ?: 0L,
                    summary = e.attr("summary")
                )
            )
        }

        return out.sortedWith(compareBy<PlexEpisode> { it.episodeIndex ?: Int.MAX_VALUE }.thenBy { it.title })
    }

    /** Every episode of a show in one call (/allLeaves), with parentIndex / index; Discover matches them to Seerr's. */
    fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexItem> =
        childItems(getXml("$serverBaseUrl/library/metadata/$showRatingKey/allLeaves", tokenOverride = serverToken))
            .filter { it.type == "episode" }

    // =====================================================================================
    // A–Z jump
    // =====================================================================================

    data class PlexTitleWindow(
        val totalSize: Int,
        val titles: List<String> // in order
    )

    private fun normLetter(s: String?): Char = LetterSearch.letterOf(s)

    private fun fetchTitleWindow(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int,
        query: LibraryQuery
    ): PlexTitleWindow {
        // ✅ Same filters and collection exclusion as the grid, or the offsets wouldn't line up.
        val url = "$serverBaseUrl/library/sections/$sectionKey/all?${containerParams(start, size)}" +
                "&includeCollections=0&${query.toQueryString()}"

        val root = getXml(url, tokenOverride = serverToken)
        val titles = ArrayList<String>(size)
        val nodes = root.childNodes
        for (i in 0 until nodes.length) {
            val e = nodes.item(i) as? Element ?: continue
            if (e.tagName !in PLEX_ITEM_TAGS) continue
            // Blank titles stay in (as "#") so list positions keep matching container offsets.
            titles.add(e.getAttribute("titleSort").ifBlank { e.getAttribute("title") })
        }
        return PlexTitleWindow(totalSize = root.attrInt("totalSize") ?: 0, titles = titles)
    }

    /**
     * Returns a container start offset to begin paging near the first item that matches that letter.
     * letter must be "A".."Z" or "#". Only meaningful for a title-sorted query.
     *
     * NOTE: This is inherently sequential (binary search depends on previous step),
     * so parallelism won’t help much here without changing the algorithm.
     */
    fun findStartForLetter(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        letter: String,
        pageSize: Int = 120,
        query: LibraryQuery = LibraryQuery()
    ): Int {
        val target = if (letter == "#") '#' else letter.firstOrNull()?.uppercaseChar() ?: return 0

        val first = fetchTitleWindow(serverBaseUrl, serverToken, sectionKey, start = 0, size = 1, query = query)
        return LetterSearch.findStart(first.totalSize, pageSize, target, ::normLetter) { start, size ->
            fetchTitleWindow(serverBaseUrl, serverToken, sectionKey, start = start, size = size, query = query).titles
        }
    }

    // =====================================================================================
    // Playback metadata and stream selection
    // =====================================================================================

    fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta {
        val root = getXml("$serverBaseUrl/library/metadata/$ratingKey?includeMarkers=1&includeChapters=1", tokenOverride = serverToken)

        fun firstElement(tag: String): Element? {
            val nodes = root.getElementsByTagName(tag)
            return if (nodes.length > 0) nodes.item(0) as? Element else null
        }

        val item = firstElement("Video")
            ?: firstElement("Directory")
            ?: firstElement("Track")
            ?: throw RuntimeException("No playable item for ratingKey=$ratingKey")

        val mediaEl = item.getElementsByTagName("Media").let { if (it.length > 0) it.item(0) as? Element else null }
        val partEl = mediaEl?.getElementsByTagName("Part")?.let { if (it.length > 0) it.item(0) as? Element else null }

        val isWatched = (item.attrInt("viewCount") ?: 0) > 0 || (item.attrLong("viewedAt") ?: 0L) > 0L

        val markerNodes = item.getElementsByTagName("Marker")
        val markers = (0 until markerNodes.length).mapNotNull { i ->
            val m = markerNodes.item(i) as? Element ?: return@mapNotNull null
            val startMs = m.attrLong("startTimeOffset") ?: return@mapNotNull null
            val endMs = m.attrLong("endTimeOffset") ?: return@mapNotNull null
            if (endMs <= startMs) return@mapNotNull null
            PlexMarker(type = (m.attr("type") ?: "").lowercase(), startMs = startMs, endMs = endMs, final = m.attrBool("final"))
        }

        val chapterNodes = item.getElementsByTagName("Chapter")
        val chapters = (0 until chapterNodes.length).mapNotNull { i ->
            val c = chapterNodes.item(i) as? Element ?: return@mapNotNull null
            val startMs = c.attrLong("startTimeOffset") ?: return@mapNotNull null
            PlexChapter(
                index = c.attrInt("index") ?: (i + 1),
                title = c.attr("tag")?.takeIf { it.isNotBlank() },
                startMs = startMs,
                endMs = c.attrLong("endTimeOffset")
            )
        }.sortedBy { it.startMs }

        val streamNodes = partEl?.getElementsByTagName("Stream")
        val videoStreamEl = (0 until (streamNodes?.length ?: 0))
            .mapNotNull { streamNodes?.item(it) as? Element }
            .firstOrNull { it.attrInt("streamType") == 1 }
        val streams = (0 until (streamNodes?.length ?: 0)).mapNotNull { i ->
            val s = streamNodes?.item(i) as? Element ?: return@mapNotNull null
            val type = s.attrInt("streamType") ?: return@mapNotNull null
            if (type != PlexStream.AUDIO && type != PlexStream.SUBTITLE) return@mapNotNull null
            val id = s.attr("id") ?: return@mapNotNull null
            PlexStream(
                id = id,
                streamType = type,
                language = s.attr("language") ?: s.attr("languageTag") ?: s.attr("languageCode"),
                languageCode = s.attr("languageCode") ?: s.attr("languageTag"),
                title = s.attr("displayTitle") ?: s.attr("extendedDisplayTitle") ?: s.attr("title"),
                codec = s.attr("codec")?.lowercase(),
                selected = s.attrBool("selected"),
                isDefault = s.attrBool("default"),
                forced = s.attrBool("forced"),
                channels = s.attrInt("channels"),
                key = s.attr("key"),
                streamIndex = s.attrInt("index")
            )
        }

        return PlexPlaybackMeta(
            ratingKey = ratingKey,
            type = item.getAttribute("type"),
            title = item.attr("title") ?: "(untitled)",
            durationMs = item.attrLong("duration"),
            mediaContainer = mediaEl?.attr("container"),
            videoCodec = mediaEl?.attr("videoCodec"),
            audioCodec = mediaEl?.attr("audioCodec"),
            partKey = partEl?.attr("key"),
            partId = partEl?.attr("id"),
            viewOffsetMs = item.attrLong("viewOffset"),
            viewedBefore = isWatched,
            parentRatingKey = item.attr("parentRatingKey"),
            grandparentRatingKey = item.attr("grandparentRatingKey"),
            grandparentTitle = item.attr("grandparentTitle"),
            parentIndex = item.attrInt("parentIndex"),
            index = item.attrInt("index"),
            parentTitle = item.attr("parentTitle"),
            year = item.attrInt("year"),
            guid = item.attr("guid"),
            summary = item.attr("summary"),
            thumb = item.attr("thumb"),
            art = item.attr("art"),
            grandparentThumb = item.attr("grandparentThumb"),
            contentRating = item.attr("contentRating"),
            rating = item.attrDouble("rating") ?: item.attrDouble("audienceRating"),
            videoResolution = mediaEl?.attr("videoResolution"),
            sourceWidth = mediaEl?.attrInt("width"),
            sourceHeight = mediaEl?.attrInt("height"),
            sourceBitrateKbps = mediaEl?.attrInt("bitrate"),
            doviProfile = videoStreamEl?.attrInt("DOVIProfile"),
            videoColorTrc = videoStreamEl?.attr("colorTrc"),
            videoBitDepth = videoStreamEl?.attrInt("bitDepth"),
            markers = markers,
            streams = streams,
            chapters = chapters,
            hasPreviewThumbs = partEl?.attr("indexes")?.split(',')?.contains("sd") == true
        )
    }

    /**
     * Tell Plex which audio/subtitle streams are selected for a part; the transcoder then uses them.
     * The same call Plex's own clients make. A [subtitleStreamId] of "0" turns subtitles off.
     */
    fun setPartStreams(
        serverBaseUrl: String,
        serverToken: String,
        partId: String,
        audioStreamId: String?,
        subtitleStreamId: String?
    ) {
        val params = buildString {
            append("allParts=1")
            audioStreamId?.let { append("&audioStreamID=").append(enc(it)) }
            subtitleStreamId?.let { append("&subtitleStreamID=").append(enc(it)) }
        }
        val req = Request.Builder()
            .url("$serverBaseUrl/library/parts/${enc(partId)}?$params")
            .plexHeaders(serverToken, clientId)
            .put(ByteArray(0).toRequestBody())
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatusException(resp.code, "HTTP ${resp.code} setting streams for part $partId")
        }
    }

    /**
     * Mark [ratingKey] watched or unwatched (a show or season marks every episode in it); unwatched also
     * clears the resume point. Blocking.
     */
    fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean) {
        val action = if (watched) "scrobble" else "unscrobble"
        val req = Request.Builder()
            .url("$serverBaseUrl/:/$action?key=${enc(ratingKey)}&identifier=com.plexapp.plugins.library")
            .plexHeaders(serverToken, clientId)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw HttpStatusException(resp.code, "HTTP ${resp.code} marking $ratingKey ${if (watched) "watched" else "unwatched"}")
        }
    }

    // =====================================================================================
    // Details page
    // =====================================================================================

    /** The Details page's metadata (cast, genres, ratings, media), without extras or related hubs. */
    fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexDetails {
        val root = getXml("$serverBaseUrl/library/metadata/${enc(ratingKey)}", tokenOverride = serverToken)
        return PlexDetailsParser.parseDetails(root) ?: throw RuntimeException("No item for ratingKey=$ratingKey")
    }

    /** Trailers, behind the scenes, scenes... */
    fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexExtra> =
        PlexDetailsParser.parseExtras(getXml("$serverBaseUrl/library/metadata/${enc(ratingKey)}/extras", tokenOverride = serverToken))

    /**
     * Plex's related hubs (collection, "More with <actor>", "Related Shows"...), in server order; when
     * there are none, `/similar` as one row. `/similar` isn't paged unless asked (2 MB for a show).
     */
    fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String): List<PlexHub> {
        val hubs = PlexDetailsParser.parseHubs(
            getXml("$serverBaseUrl/library/metadata/${enc(ratingKey)}/related", tokenOverride = serverToken)
        )
        if (hubs.isNotEmpty()) return hubs
        val similar = getXml(
            "$serverBaseUrl/library/metadata/${enc(ratingKey)}/similar?${containerParams(0, PlexDetailsParser.MAX_HUB_ITEMS)}",
            tokenOverride = serverToken
        )
        return listOfNotNull(PlexDetailsParser.parseSimilar(similar))
    }

    /** An actor's titles in one library section (a Role's `id`, as in its `filter="actor=ID"`). */
    fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int = 60): List<PlexItem> {
        val root = getXml(
            "$serverBaseUrl/library/sections/${enc(sectionId)}/all?actor=${enc(actorId)}&sort=year:desc&${containerParams(0, size)}",
            tokenOverride = serverToken
        )
        return childItems(root)
    }

    // =====================================================================================
    // XML helpers
    // =====================================================================================

    private fun parseItem(e: Element): PlexItem? = parsePlexItem(e)

    private fun childItems(parent: Element): List<PlexItem> = plexChildItems(parent)

    private fun parseHubs(root: Element): List<PlexHub> = parsePlexHubs(root)

    private fun containerParams(start: Int, size: Int): String =
        "X-Plex-Container-Start=$start&X-Plex-Container-Size=$size"

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}

private val PLEX_ITEM_TAGS = setOf("Video", "Directory", "Track")

/** One library item (Video/Directory/Track) as a card. */
internal fun parsePlexItem(e: Element): PlexItem? {
    val ratingKey = e.attr("ratingKey") ?: return null
    return PlexItem(
        ratingKey = ratingKey,
        title = e.attr("title") ?: "(untitled)",
        type = e.attr("type") ?: e.tagName.lowercase(),
        titleSort = e.attr("titleSort"),
        year = e.attrInt("year"),
        thumb = e.attr("thumb"),
        art = e.attr("art"),
        summary = e.attr("summary"),
        durationMs = e.attrLong("duration"),
        viewOffsetMs = e.attrLong("viewOffset") ?: 0L,
        viewCount = e.attrInt("viewCount") ?: 0,
        leafCount = e.attrInt("leafCount"),
        viewedLeafCount = e.attrInt("viewedLeafCount"),
        grandparentTitle = e.attr("grandparentTitle"),
        grandparentThumb = e.attr("grandparentThumb"),
        parentIndex = e.attrInt("parentIndex"),
        index = e.attrInt("index"),
        parentRatingKey = e.attr("parentRatingKey"),
        grandparentRatingKey = e.attr("grandparentRatingKey"),
        addedAt = e.attrLong("addedAt"),
        contentRating = e.attr("contentRating"),
        rating = e.attrDouble("rating") ?: e.attrDouble("audienceRating")
    )
}

/** Items directly under [parent], in server order (not nested Media/Genre/... nodes). */
internal fun plexChildItems(parent: Element): List<PlexItem> {
    val out = ArrayList<PlexItem>()
    val nodes = parent.childNodes
    for (i in 0 until nodes.length) {
        val e = nodes.item(i) as? Element ?: continue
        if (e.tagName !in PLEX_ITEM_TAGS) continue
        parsePlexItem(e)?.let(out::add)
    }
    return out
}

/** Every non-empty `<Hub>` under [root], in server order. */
internal fun parsePlexHubs(root: Element): List<PlexHub> {
    val hubs = root.getElementsByTagName("Hub")
    val out = ArrayList<PlexHub>()
    for (i in 0 until hubs.length) {
        val h = hubs.item(i) as? Element ?: continue
        val items = plexChildItems(h)
        if (items.isEmpty()) continue
        out.add(
            PlexHub(
                identifier = h.attr("hubIdentifier") ?: "",
                key = h.attr("key"),
                title = h.attr("title") ?: "",
                type = h.attr("type") ?: "",
                more = h.attrBool("more"),
                items = items
            )
        )
    }
    return out
}

internal fun Element.attr(name: String): String? = getAttribute(name).takeIf { it.isNotBlank() }
internal fun Element.attrInt(name: String): Int? = getAttribute(name).toIntOrNull()
internal fun Element.attrLong(name: String): Long? = getAttribute(name).toLongOrNull()
internal fun Element.attrDouble(name: String): Double? = getAttribute(name).toDoubleOrNull()
internal fun Element.attrBool(name: String): Boolean = getAttribute(name).let { it == "1" || it.equals("true", ignoreCase = true) }

/** Where a letter starts in a title-sorted list that can only be read a page at a time. */
object LetterSearch {
    /** A title's A–Z strip letter; anything else is '#'. */
    fun letterOf(s: String?): Char {
        if (s.isNullOrBlank()) return '#'
        val c = s.trim().first().uppercaseChar()
        return if (c in 'A'..'Z') c else '#'
    }

    /**
     * The offset of the first title whose letter is at or after [target] (the list's end when there
     * is none), found by a binary search over pages for the first page that reaches the letter.
     * ✅ It used to stop at the first page whose letters *spanned* the target, so a letter that began
     * on the page before the one probed (C at 100–150, probe at 120) was entered mid-way.
     */
    fun findStart(
        total: Int,
        pageSize: Int,
        target: Char,
        letterOf: (String?) -> Char,
        fetch: (start: Int, size: Int) -> List<String>
    ): Int {
        if (total <= 0 || pageSize <= 0) return 0
        var lo = 0
        var hi = (total - 1) / pageSize
        var foundPage = -1
        var foundTitles: List<String> = emptyList()
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val titles = fetch(mid * pageSize, pageSize)
            if (titles.isNotEmpty() && letterOf(titles.last()) >= target) {
                foundPage = mid
                foundTitles = titles
                hi = mid - 1
            } else if (titles.isEmpty()) {
                hi = mid - 1 // past the real end (the library shrank): look lower
            } else {
                lo = mid + 1
            }
        }
        if (foundPage < 0) return total - 1
        val idx = foundTitles.indexOfFirst { letterOf(it) >= target }.coerceAtLeast(0)
        return (foundPage * pageSize + idx).coerceIn(0, total - 1)
    }
}
