package com.example.plexsync.seerr

import android.util.Log
import android.util.LruCache
import com.example.plexsync.AppPrefs
import com.example.plexsync.PlexHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Seerr (Overseerr's successor): discover, search and request movies and shows. Blocking; call on IO.
 *
 * ✅ No sign-in screen: Seerr's own "Sign in with Plex" ends in POST /auth/plex with the Plex token, and
 * the app already holds that token, so this signs in quietly as whoever is watching (the active Plex Home
 * user). The session cookie is kept with a tag of the token it belongs to, so a user switch or a new
 * sign-in starts a new Seerr session, and a 401 (expired session) signs in again once.
 */
class SeerrApi(private val prefs: AppPrefs) {

    companion object {
        /** ✅ Hardcoded like the sync server's address. */
        const val URL = "https://seerr.example.com"
        private const val TAG = "PlexSeerr"
        private val JSON = "application/json".toMediaType()
        /** After a refusal, try signing in again after this long (the admin may have imported the user). */
        private const val REFUSED_RETRY_MS = 5 * 60_000L

        /** Seerr serves TMDB's paths (cacheImages is off); the same sizes as its web UI. */
        fun posterUrl(path: String?): String? = path?.let { "https://image.tmdb.org/t/p/w300_and_h450_face$it" }
        fun backdropUrl(path: String?): String? = path?.let { "https://image.tmdb.org/t/p/w1280$it" }
    }

    private val lock = Any()
    @Volatile private var user: Pair<String, SeerrUser>? = null   // token tag -> user
    @Volatile private var publicSettings: SeerrSettings? = null
    /** Seerr refused this token (not a Seerr user): token tag and when, so searches don't sign in on every key. */
    @Volatile private var refused: Pair<String, Long>? = null
    private val details = LruCache<String, SeerrDetails>(150)
    private val seasonEpisodes = LruCache<String, List<SeerrEpisode>>(60)

    /**
     * What a request or a cancel did to a title, by [SeerrTitle.key], so lists loaded before it show the
     * new state (discover rows don't reload when coming back from a title's page).
     */
    private val statusOverrides = ConcurrentHashMap<String, Int>()

    // ------------------- session -------------------

    private fun tokenTag(token: String) = Integer.toHexString(token.hashCode())

    /** The session cookie for the active Plex token, signing in when there is none. */
    private fun cookie(): String {
        val token = prefs.activeToken
        val tag = tokenTag(token)
        prefs.seerrSession?.let { saved ->
            if (saved.substringBefore('\n') == tag) return saved.substringAfter('\n')
        }
        refused?.let { (t, at) -> if (t == tag && System.currentTimeMillis() - at < REFUSED_RETRY_MS) throw SeerrNotAUserException() }
        return synchronized(lock) {
            // Another call may have signed in while this one waited.
            prefs.seerrSession?.takeIf { it.substringBefore('\n') == tag }?.substringAfter('\n') ?: signIn(token, tag)
        }
    }

    private fun signIn(token: String, tag: String): String {
        val body = JSONObject().put("authToken", token).toString().toRequestBody(JSON)
        val req = Request.Builder().url("$URL/api/v1/auth/plex").post(body).header("Accept", "application/json").build()
        PlexHttp.client.newCall(req).execute().use { res ->
            val text = res.body.string()
            if (res.code == 403) {
                refused = tag to System.currentTimeMillis()
                throw SeerrNotAUserException()
            }
            if (!res.isSuccessful) throw SeerrException(res.code, errorMessage(text) ?: "Seerr sign-in failed (HTTP ${res.code})")
            // connect.sid is the session; anything else Seerr sets (XSRF-TOKEN when CSRF protection is on) goes along too.
            val cookies = res.headers("Set-Cookie").map { it.substringBefore(';').trim() }.filter { '=' in it }
            if (cookies.isEmpty()) throw SeerrException(res.code, "Seerr didn't start a session")
            val cookie = cookies.joinToString("; ")
            prefs.seerrSession = "$tag\n$cookie"
            runCatching { parseUser(JSONObject(text)) }.getOrNull()?.let { user = tag to it }
            Log.i(TAG, "Signed in to Seerr")
            return cookie
        }
    }

    /** Forget the session (Settings › sign out, user switch): the next call signs in again. */
    fun forgetSession() {
        prefs.seerrSession = null
        user = null
        refused = null
    }

    private fun call(method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        for (attempt in 0..1) {
            val cookie = cookie()
            val reqBody: RequestBody? = body?.toString()?.toRequestBody(JSON)
                ?: if (method == "POST") "".toRequestBody(JSON) else null
            val req = Request.Builder()
                .url("$URL/api/v1$path")
                .method(method, reqBody)
                .header("Accept", "application/json")
                .header("Cookie", cookie)
                .apply {
                    cookie.split("; ").firstOrNull { it.startsWith("XSRF-TOKEN=") }
                        ?.let { header("X-XSRF-TOKEN", URLDecoder.decode(it.substringAfter('='), "UTF-8")) }
                }
                .build()
            val (code, text) = PlexHttp.client.newCall(req).execute().use { it.code to it.body.string() }
            if (code == 401 && attempt == 0) {
                // The session expired (or Seerr restarted without its session store): sign in again once.
                forgetSession()
                continue
            }
            if (code !in 200..299) throw SeerrException(code, errorMessage(text) ?: "Seerr error (HTTP $code)")
            return code to text
        }
        throw SeerrException(401, "Couldn't sign in to Seerr")
    }

    private fun get(path: String): JSONObject = JSONObject(call("GET", path).second)

    private fun errorMessage(text: String): String? = runCatching {
        val j = JSONObject(text)
        j.str("message") ?: j.str("error")
    }.getOrNull()

    // ------------------- who / settings -------------------

    /** The signed-in Seerr user (signing in first when needed). */
    fun me(): SeerrUser {
        val tag = tokenTag(prefs.activeToken)
        user?.let { (t, u) -> if (t == tag) return u }
        val u = parseUser(get("/auth/me"))
        user = tag to u
        return u
    }

    fun settings(): SeerrSettings {
        publicSettings?.let { return it }
        val req = Request.Builder().url("$URL/api/v1/settings/public").header("Accept", "application/json").build()
        val j = PlexHttp.client.newCall(req).execute().use { resp ->
            val text = resp.body.string()
            // An error page (proxy 502, maintenance) isn't JSON; say what happened instead of a parse error.
            if (!resp.isSuccessful) throw SeerrException(resp.code, errorMessage(text) ?: "Seerr error (HTTP ${resp.code})")
            JSONObject(text)
        }
        return SeerrSettings(
            hideAvailable = j.optBoolean("hideAvailable"),
            partialRequests = j.optBoolean("partialRequestsEnabled", true),
            specialEpisodes = j.optBoolean("enableSpecialEpisodes")
        ).also { publicSettings = it }
    }

    fun quota(userId: Int): SeerrQuota {
        val j = get("/user/$userId/quota")
        fun part(o: JSONObject?) = SeerrQuotaPart(
            limit = o?.int("limit")?.takeIf { it > 0 },
            remaining = o?.int("remaining"),
            days = o?.int("days")
        )
        return SeerrQuota(part(j.optJSONObject("movie")), part(j.optJSONObject("tv")))
    }

    // ------------------- browsing -------------------

    /** A discover list: "trending", "movies", "tv", "movies/upcoming", "tv/upcoming". */
    fun discover(list: String, page: Int): SeerrPage<SeerrTitle> = titlesPage(get("/discover/$list?page=$page"))

    /** Movies and shows matching [query] (people and collections are left out). */
    fun search(query: String, page: Int = 1): SeerrPage<SeerrTitle> {
        // ✅ Seerr rejects '+' for spaces and some reserved characters: encode like encodeURIComponent.
        val q = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return titlesPage(get("/search?query=$q&page=$page"))
    }

    private fun titlesPage(j: JSONObject): SeerrPage<SeerrTitle> = SeerrPage(
        items = j.optJSONArray("results").objects().mapNotNull(::parseTitle),
        page = j.optInt("page", 1),
        totalPages = j.optInt("totalPages", 1)
    )

    /** A title's page; cached unless [fresh]. */
    fun details(mediaType: String, tmdbId: Int, fresh: Boolean = false): SeerrDetails {
        val key = "$mediaType:$tmdbId"
        if (!fresh) details.get(key)?.let { return it }
        val j = get(if (mediaType == "movie") "/movie/$tmdbId" else "/tv/$tmdbId")
        val title = parseTitle(j.put("mediaType", mediaType)) ?: throw SeerrException(500, "Seerr sent an unreadable title")
        val info = j.optJSONObject("mediaInfo")
        val seasonStatus = info?.optJSONArray("seasons").objects().associate { it.optInt("seasonNumber") to it.optInt("status", MediaStatus.UNKNOWN) }
        val d = SeerrDetails(
            title = title,
            tagline = j.str("tagline"),
            runtimeMin = j.int("runtime")?.takeIf { it > 0 }
                ?: j.optJSONArray("episodeRunTime")?.let { if (it.length() > 0) it.optInt(0) else null }?.takeIf { it > 0 },
            genres = j.optJSONArray("genres").objects().mapNotNull { it.str("name") },
            seasons = j.optJSONArray("seasons").objects().map { s ->
                val n = s.optInt("seasonNumber")
                SeerrSeason(
                    number = n,
                    name = s.str("name") ?: "Season $n",
                    episodeCount = s.optInt("episodeCount"),
                    airDate = s.str("airDate"),
                    status = seasonStatus[n] ?: MediaStatus.UNKNOWN
                )
            },
            requests = info?.optJSONArray("requests").objects().mapNotNull { parseRequest(it, info) }
        )
        details.put(key, d)
        statusOverrides.remove(key)
        return d
    }

    /** Every episode of season [season] of show [tmdbId] (TMDB's list: aired or not, on Plex or not); cached. */
    fun episodes(tmdbId: Int, season: Int): List<SeerrEpisode> {
        val key = "$tmdbId:$season"
        seasonEpisodes.get(key)?.let { return it }
        val j = get("/tv/$tmdbId/season/$season")
        val list = j.optJSONArray("episodes").objects().map { e ->
            val n = e.optInt("episodeNumber")
            SeerrEpisode(
                season = e.optInt("seasonNumber", season),
                number = n,
                name = e.str("name") ?: "Episode $n",
                airDate = e.str("airDate"),
                overview = e.str("overview")
            )
        }.sortedBy { it.number }
        seasonEpisodes.put(key, list)
        return list
    }

    /** The newest requests: everyone's for a request manager (or [requestedBy] only); [filter] as Seerr's (pending, all, ...). */
    fun requests(filter: String, requestedBy: Int? = null, take: Int = 20, skip: Int = 0): SeerrPage<SeerrRequest> {
        val by = requestedBy?.let { "&requestedBy=$it" }.orEmpty()
        val j = get("/request?take=$take&skip=$skip&filter=$filter&sort=added$by")
        val info = j.optJSONObject("pageInfo")
        return SeerrPage(
            items = j.optJSONArray("results").objects().mapNotNull { parseRequest(it, null) },
            page = info?.optInt("page", 1) ?: 1,
            totalPages = info?.optInt("pages", 1) ?: 1
        )
    }

    // ------------------- requesting -------------------

    /** Request a movie, or [seasons] of a show (null = every season); Seerr's reply message on refusal. */
    fun request(title: SeerrTitle, seasons: List<Int>?): SeerrRequest? {
        val body = JSONObject()
            .put("mediaType", title.mediaType)
            .put("mediaId", title.tmdbId)
        if (!title.isMovie) body.put("seasons", seasons?.let { JSONArray(it) } ?: "all")
        val (code, text) = call("POST", "/request", body)
        // ✅ 202 is Seerr's "No seasons available to request", sent as an error.
        if (code == 202) throw SeerrException(code, errorMessage(text) ?: "Nothing left to request")
        details.remove(title.key)
        return runCatching { parseRequest(JSONObject(text), null) }.getOrNull()?.also {
            statusOverrides[title.key] = if (it.status == RequestStatus.APPROVED) MediaStatus.PROCESSING else MediaStatus.PENDING
        }
    }

    /** Cancel (delete) a request: your own pending one, or any for a request manager. */
    fun cancel(request: SeerrRequest) {
        call("DELETE", "/request/${request.id}")
        details.remove("${request.mediaType}:${request.tmdbId}")
    }

    /** Request managers: approve or decline a pending request. */
    fun setApproved(request: SeerrRequest, approve: Boolean) {
        call("POST", "/request/${request.id}/${if (approve) "approve" else "decline"}")
        details.remove("${request.mediaType}:${request.tmdbId}")
    }

    /** The title's status as last seen on its page or set by a request here, over what a list said. */
    fun statusOf(title: SeerrTitle): Int = statusOverrides[title.key] ?: title.status

    /** Remember a status seen on a title's page, for lists loaded before it. */
    fun noteStatus(title: SeerrTitle) {
        statusOverrides[title.key] = title.status
    }

    // ------------------- parsing -------------------

    private fun parseUser(j: JSONObject) = SeerrUser(
        id = j.optInt("id"),
        displayName = j.str("displayName") ?: j.str("plexUsername") ?: j.str("username") ?: "You",
        permissions = j.optLong("permissions")
    )

    private fun parseTitle(j: JSONObject): SeerrTitle? {
        val type = j.str("mediaType")?.takeIf { it == "movie" || it == "tv" } ?: return null
        val info = j.optJSONObject("mediaInfo")
        val date = if (type == "movie") j.str("releaseDate") else j.str("firstAirDate")
        return SeerrTitle(
            tmdbId = j.optInt("id").takeIf { it > 0 } ?: return null,
            mediaType = type,
            title = (if (type == "movie") j.str("title") else j.str("name")) ?: j.str("originalTitle") ?: j.str("originalName") ?: "Untitled",
            year = date?.take(4)?.toIntOrNull(),
            posterPath = j.str("posterPath"),
            backdropPath = j.str("backdropPath"),
            overview = j.str("overview"),
            voteAverage = j.optDouble("voteAverage").takeIf { !it.isNaN() && it > 0.0 },
            status = info?.optInt("status", MediaStatus.UNKNOWN) ?: MediaStatus.UNKNOWN,
            ratingKey = info?.str("ratingKey")
        )
    }

    /** A request; [media] is its title's mediaInfo when the request sits inside it (no "media" of its own). */
    private fun parseRequest(j: JSONObject, media: JSONObject?): SeerrRequest? {
        val m = j.optJSONObject("media") ?: media ?: return null
        val by = j.optJSONObject("requestedBy")
        return SeerrRequest(
            id = j.optInt("id").takeIf { it > 0 } ?: return null,
            status = j.optInt("status", RequestStatus.PENDING),
            mediaType = j.str("type") ?: m.str("mediaType") ?: return null,
            tmdbId = m.optInt("tmdbId").takeIf { it > 0 } ?: return null,
            mediaStatus = m.optInt("status", MediaStatus.UNKNOWN),
            ratingKey = m.str("ratingKey"),
            requestedById = by?.int("id"),
            requestedByName = by?.let { it.str("displayName") ?: it.str("plexUsername") ?: it.str("username") },
            seasons = j.optJSONArray("seasons").objects().map { it.optInt("seasonNumber") }.sorted(),
            createdAt = j.str("createdAt")
        )
    }
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

private fun JSONObject.str(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

private fun JSONObject.int(name: String): Int? = if (isNull(name) || !has(name)) null else optInt(name)
