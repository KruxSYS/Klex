package com.example.plexsync

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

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

        // ✅ One client for every PlexApi instance: each OkHttpClient owns its own pools and threads.
        private val HTTP: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
                .callTimeout(20, TimeUnit.SECONDS)
                .build()
        }

        // Short timeouts for /identity probes; shares HTTP's connection pool.
        private val PROBE_HTTP: OkHttpClient by lazy {
            HTTP.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .callTimeout(4, TimeUnit.SECONDS)
                .build()
        }
    }

    private val http: OkHttpClient get() = HTTP

    data class PlexPage<T>(
        val totalSize: Int,
        val items: List<T>
    )

    class HttpStatusException(val code: Int, msg: String) : RuntimeException(msg)

    private fun getXml(url: String, tokenOverride: String? = null): Element {
        val useToken = tokenOverride ?: token

        val req = Request.Builder()
            .url(url)
            .header("X-Plex-Token", useToken)
            .header("Accept", "application/xml")
            .header("X-Plex-Client-Identifier", clientId)
            .header("X-Plex-Product", "PlexSync")
            .header("X-Plex-Version", "1.0")
            .header("X-Plex-Platform", "Android")
            .header("X-Plex-Device", "AndroidTV")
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

    private fun getXmlWithResponse(url: String): Pair<Element, Int> {
        val req = Request.Builder()
            .url(url)
            .header("X-Plex-Token", token)
            .header("Accept", "application/xml")
            .header("X-Plex-Client-Identifier", clientId)
            .header("X-Plex-Product", "PlexSync")
            .header("X-Plex-Version", "1.0")
            .header("X-Plex-Platform", "Android")
            .header("X-Plex-Device", "AndroidTV")
            .build()

        http.newCall(req).execute().use { resp ->
            val code = resp.code
            val body = resp.body?.bytes() ?: ByteArray(0)
            if (!resp.isSuccessful) {
                throw HttpStatusException(code, "HTTP $code for $url")
            }

            val doc = DocumentBuilderFactory.newInstance()
                .newDocumentBuilder()
                .parse(ByteArrayInputStream(body))

            return doc.documentElement to code
        }
    }

    private fun isConnectionReachable(baseUrl: String, serverToken: String): Boolean {
        return try {
            val url = baseUrl.trimEnd('/') + "/identity"
            val req = Request.Builder()
                .url(url)
                .header("X-Plex-Token", serverToken)
                .build()

            PROBE_HTTP.newCall(req).execute().use { resp -> resp.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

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
            val now = System.nanoTime()
            val leftNs = deadlineNs - now
            if (leftNs <= 0) break

            val fut = ecs.poll(leftNs, TimeUnit.NANOSECONDS) ?: break
            remaining--

            try {
                val ok = fut.get()
                if (ok != null) {
                    // "Best reachable" found quickly; return it.
                    return ok
                }
            } catch (_: Exception) {
                // ignore and keep waiting
            }
        }

        // Fallback: just return first in priority list
        return candidates.firstOrNull()
    }

    /**
     * Parallel fallback: try /library/sections across candidates in parallel and return first success.
     * We still treat 401/403 as "try others".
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
                val updatedServer = server.copy(baseUrl = base)
                return updatedServer to sections
            } catch (t: Throwable) {
                lastErr = t
                val code = (t as? HttpStatusException)?.code
                // keep trying on auth issues or network issues (parallel already in-flight)
                if (code == 401 || code == 403) {
                    continue
                }
                continue
            }
        }

        throw lastErr ?: RuntimeException("No candidates worked")
    }

    /**
     * Discover servers (Resources).
     * NOTE: This requires plex.tv auth token (your saved token usually works).
     *
     * Speedup: candidate /identity probes are done in parallel per-server.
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

                Log.d(TAG_RES, "Conn #$j uri=$uri protocol=$protocol local=$local")

                when {
                    local == "1" && protocol == "https" -> ordered.add(0, uri)
                    local == "1" && protocol == "http" -> ordered.add(0, uri)
                    protocol == "https" -> ordered.add(uri)
                    else -> ordered.add(uri)
                }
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

    data class PlexTitleWindow(
        val totalSize: Int,
        val titles: List<String> // in order
    )

    private fun normLetter(s: String?): Char {
        if (s.isNullOrBlank()) return '#'
        val c = s.trim().first().uppercaseChar()
        return if (c in 'A'..'Z') c else '#'
    }

    private fun parseTotalSize(root: Element): Int {
        val v = root.getAttribute("totalSize")
        return v.toIntOrNull() ?: 0
    }

    private fun fetchTitleWindow(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int
    ): PlexTitleWindow {
        val url = "$serverBaseUrl/library/sections/$sectionKey/all" +
                "?X-Plex-Container-Start=$start" +
                "&X-Plex-Container-Size=$size" +
                "&sort=titleSort:asc"

        val root = getXml(url, tokenOverride = serverToken)
        val total = parseTotalSize(root)

        val titles = ArrayList<String>(size)

        fun addTitles(tag: String) {
            val nodes = root.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                val t = e.getAttribute("titleSort").ifBlank { e.getAttribute("title") }
                if (t.isNotBlank()) titles.add(t)
            }
        }

        addTitles("Video")
        addTitles("Directory")
        addTitles("Track")

        return PlexTitleWindow(totalSize = total, titles = titles)
    }

    /**
     * Returns a container start offset to begin paging near the first item that matches that letter.
     * letter must be "A".."Z" or "#".
     *
     * NOTE: This is inherently sequential (binary search depends on previous step),
     * so parallelism won’t help much here without changing the algorithm.
     */
    fun findStartForLetter(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        letter: String,
        pageSize: Int = 120
    ): Int {
        val target = if (letter == "#") '#' else letter.first().uppercaseChar()

        val first = fetchTitleWindow(serverBaseUrl, serverToken, sectionKey, start = 0, size = 1)
        val total = first.totalSize
        if (total <= 0) return 0

        var low = 0
        var high = total - 1

        while (low <= high) {
            val mid = (low + high) / 2
            val pageStart = (mid / pageSize) * pageSize
            val w = fetchTitleWindow(serverBaseUrl, serverToken, sectionKey, start = pageStart, size = pageSize)

            if (w.titles.isEmpty()) return pageStart.coerceIn(0, total - 1)

            val firstL = normLetter(w.titles.first())
            val lastL = normLetter(w.titles.last())

            when {
                target < firstL -> high = pageStart - 1
                target > lastL -> low = pageStart + pageSize
                else -> {
                    var idxInPage = 0
                    while (idxInPage < w.titles.size && normLetter(w.titles[idxInPage]) < target) idxInPage++
                    val absolute = pageStart + idxInPage
                    return absolute.coerceIn(0, total - 1)
                }
            }
        }

        return low.coerceIn(0, total - 1)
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

            out.add(
                PlexSection(
                    key = e.getAttribute("key"),
                    title = e.getAttribute("title"),
                    type = type
                )
            )
        }

        return out
    }

    fun fetchSectionItemsPaged(
        serverBaseUrl: String,
        serverToken: String,
        sectionKey: String,
        start: Int,
        size: Int,
        sort: String = "titleSort:asc"
    ): PlexPage<PlexMediaItem> {
        val url = "$serverBaseUrl/library/sections/$sectionKey/all" +
                "?X-Plex-Container-Start=$start" +
                "&X-Plex-Container-Size=$size" +
                "&sort=$sort"

        val root = getXml(url, tokenOverride = serverToken)
        val totalSize = root.getAttribute("totalSize").toIntOrNull() ?: 0

        val out = mutableListOf<PlexMediaItem>()

        fun addFromTag(tag: String) {
            val nodes = root.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val e = nodes.item(i) as? Element ?: continue
                val ratingKey = e.getAttribute("ratingKey").takeIf { it.isNotBlank() } ?: continue
                val title = e.getAttribute("title").ifBlank { "(untitled)" }
                val type = e.getAttribute("type").ifBlank { tag.lowercase() }
                val year = e.getAttribute("year").takeIf { it.isNotBlank() }
                val thumb = e.getAttribute("thumb").takeIf { it.isNotBlank() }
                val summary = e.getAttribute("summary").takeIf { it.isNotBlank() }
                out.add(PlexMediaItem(ratingKey, title, type, year, thumb, summary))
            }
        }

        addFromTag("Video")
        addFromTag("Directory")
        addFromTag("Track")

        return PlexPage(totalSize = totalSize, items = out)
    }

    fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String): List<PlexSeason> {
        val root = getXml("$serverBaseUrl/library/metadata/$showRatingKey/children", tokenOverride = serverToken)
        val dirs = root.getElementsByTagName("Directory")

        val out = mutableListOf<PlexSeason>()
        for (i in 0 until dirs.length) {
            val e = dirs.item(i) as? Element ?: continue
            if (e.getAttribute("type") != "season") continue

            val ratingKey = e.getAttribute("ratingKey").takeIf { it.isNotBlank() } ?: continue
            val title = e.getAttribute("title").ifBlank { "Season" }
            val idx = e.getAttribute("index").toIntOrNull()
            out.add(PlexSeason(ratingKey, title, idx))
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

            val ratingKey = e.getAttribute("ratingKey").takeIf { it.isNotBlank() } ?: continue
            val title = e.getAttribute("title").ifBlank { "Episode" }
            val sIdx = e.getAttribute("parentIndex").toIntOrNull()
            val eIdx = e.getAttribute("index").toIntOrNull()
            val thumb = e.getAttribute("thumb").takeIf { it.isNotBlank() }
            val isWatched =
                (e.getAttribute("viewCount").toIntOrNull() ?: 0) > 0 ||
                        (e.getAttribute("viewedAt").toLongOrNull() ?: 0L) > 0L

            out.add(PlexEpisode(ratingKey, title, sIdx, eIdx, thumb, isWatched))
        }

        return out.sortedWith(compareBy<PlexEpisode> { it.episodeIndex ?: Int.MAX_VALUE }.thenBy { it.title })
    }

    fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta {
        val root = getXml("$serverBaseUrl/library/metadata/$ratingKey", tokenOverride = serverToken)

        fun firstElement(tag: String): Element? {
            val nodes = root.getElementsByTagName(tag)
            return if (nodes.length > 0) nodes.item(0) as? Element else null
        }

        val item = firstElement("Video")
            ?: firstElement("Directory")
            ?: firstElement("Track")
            ?: throw RuntimeException("No playable item for ratingKey=$ratingKey")

        val parentRatingKey = item.getAttribute("parentRatingKey").takeIf { it.isNotBlank() }
        val grandparentRatingKey = item.getAttribute("grandparentRatingKey").takeIf { it.isNotBlank() }

        val type = item.getAttribute("type")
        val title = item.getAttribute("title").ifBlank { "(untitled)" }
        val durationMs = item.getAttribute("duration").toLongOrNull()
        val viewOffsetMs = item.getAttribute("viewOffset").toLongOrNull()

        val grandparentTitle = item.getAttribute("grandparentTitle").takeIf { it.isNotBlank() }
        val parentIndex = item.getAttribute("parentIndex").toIntOrNull()
        val index = item.getAttribute("index").toIntOrNull()

        val mediaEl = item.getElementsByTagName("Media").let { if (it.length > 0) it.item(0) as? Element else null }
        val container = mediaEl?.getAttribute("container")?.takeIf { it.isNotBlank() }
        val videoCodec = mediaEl?.getAttribute("videoCodec")?.takeIf { it.isNotBlank() }
        val audioCodec = mediaEl?.getAttribute("audioCodec")?.takeIf { it.isNotBlank() }

        val partEl = mediaEl?.getElementsByTagName("Part").let { if (it != null && it.length > 0) it.item(0) as? Element else null }
        val partKey = partEl?.getAttribute("key")?.takeIf { it.isNotBlank() }
        val partId = partEl?.getAttribute("id")?.takeIf { it.isNotBlank() }
        val isWatched =
            (item.getAttribute("viewCount").toIntOrNull() ?: 0) > 0 ||
                    (item.getAttribute("viewedAt").toLongOrNull() ?: 0L) > 0L

        return PlexPlaybackMeta(
            ratingKey, type, title, durationMs,
            container, videoCodec, audioCodec,
            partKey, partId,
            viewOffsetMs, isWatched, parentRatingKey, grandparentRatingKey, grandparentTitle, parentIndex, index,
            parentTitle = item.getAttribute("parentTitle").takeIf { it.isNotBlank() },
            year = item.getAttribute("year").toIntOrNull(),
            guid = item.getAttribute("guid").takeIf { it.isNotBlank() }
        )
    }
}
