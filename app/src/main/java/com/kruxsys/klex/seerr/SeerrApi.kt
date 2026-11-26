package com.kruxsys.klex.seerr

import android.util.Log
import android.util.LruCache
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.PlexHttp
import com.kruxsys.klex.link.LinkHttp
import com.kruxsys.klex.link.SecretStore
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
 * Seerr (Overseerr / Jellyseerr): discover, search and request movies and shows. Blocking; call on IO.
 *
 * The server is the user's own, linked in Settings › Connected services ([link]): its base URL is
 * [AppPrefs.seerrUrl] (no `/api/v1`; added here). Three ways to sign in, each checked with `/auth/me`:
 * - [SeerrAuth.PLEX]: ✅ Seerr's own "Sign in with Plex" is POST /auth/plex with the Plex token, which the
 *   app already holds, so this signs in quietly as whoever is watching (the active Plex Home user). The
 *   session cookie is tagged with the token it belongs to, so a user switch starts a new session, and a
 *   401 (expired session) signs in again once.
 * - [SeerrAuth.LOCAL]: POST /auth/local with email + password once; only the session cookie is kept.
 *   When it expires the user links again (the password isn't stored).
 * - [SeerrAuth.API_KEY]: `X-Api-Key` on every request (acts as the key's owner, usually the admin).
 * The cookie and API key live in [SecretStore], never in plain prefs, and are never logged.
 */
class SeerrApi(private val prefs: AppPrefs, private val secrets: SecretStore) {

    companion object {
        private const val TAG = "PlexSeerr"
        private val JSON = "application/json".toMediaType()
        /** After a refusal, try signing in again after this long (the admin may have imported the user). */
        private const val REFUSED_RETRY_MS = 5 * 60_000L
        private const val LOCAL_TAG = "local"

        /** Seerr serves TMDB's paths (cacheImages is off); the same sizes as its web UI. */
        fun posterUrl(path: String?): String? = path?.let { "https://image.tmdb.org/t/p/w300_and_h450_face$it" }
        fun backdropUrl(path: String?): String? = path?.let { "https://image.tmdb.org/t/p/w1280$it" }
        fun profileUrl(path: String?): String? = path?.let { "https://image.tmdb.org/t/p/w185$it" }

        /** A typed Seerr address as a base URL (scheme added, trailing `/` and `/api/v1` removed), or null. */
        fun normaliseUrl(raw: String?): String? = LinkHttp.normaliseBaseUrl(raw, listOf("/api/v1"))
    }

    private val lock = Any()
    @Volatile private var user: Pair<String, SeerrUser>? = null   // session tag -> user
    @Volatile private var publicSettings: SeerrSettings? = null
    /** Seerr refused this token (not a Seerr user): token tag and when, so searches don't sign in on every key. */
    @Volatile private var refused: Pair<String, Long>? = null
    private val details = LruCache<String, SeerrDetails>(150)
    private val seasonEpisodes = LruCache<String, List<SeerrEpisode>>(60)
    private val ratingsCache = LruCache<String, SeerrRatings>(150)

    /**
     * What a request or a cancel did to a title, by [SeerrTitle.key], so lists loaded before it show the
     * new state (discover rows don't reload when coming back from a title's page).
     */
    private val statusOverrides = ConcurrentHashMap<String, Int>()

    // ------------------- link -------------------

    /** Whether a Seerr server is linked (Discover shows its "Link Seerr" state otherwise). */
    val isLinked: Boolean get() = prefs.seerrUrl != null

    /** "name @ host" while linked. */
    val linkedAs: String? get() = prefs.seerrUrl?.let { prefs.seerrLinkedAs }

    private fun base(): String = prefs.seerrUrl ?: throw SeerrNotLinkedException()

    /**
     * Checks [method] against the Seerr at [rawUrl] and, only when `/auth/me` answers, saves the link
     * (replacing any previous one). Returns the signed-in user. Throws [SeerrException] with a reason.
     */
    fun link(rawUrl: String?, method: String, email: String?, password: String?, apiKey: String?): SeerrUser {
        val url = normaliseUrl(rawUrl) ?: throw SeerrException(0, "Enter the Seerr address, like https://seerr.example.com")
        val auth = SeerrAuth.of(method)
        var cookie: String? = null
        var key: String? = null
        when (auth) {
            SeerrAuth.PLEX -> cookie = signInPlex(url, prefs.activeToken, tag = null)
            SeerrAuth.LOCAL -> {
                if (email.isNullOrBlank() || password.isNullOrEmpty()) throw SeerrException(0, "Enter your Seerr email and password.")
                cookie = signInLocal(url, email.trim(), password)
            }
            SeerrAuth.API_KEY -> {
                key = apiKey?.trim()?.takeIf { it.isNotEmpty() } ?: throw SeerrException(0, "Enter the API key from Seerr › Settings › General.")
            }
        }
        val me = runCatching { parseUser(JSONObject(rawGet(url, "/auth/me", cookie, key))) }.getOrElse { e ->
            throw when {
                e is SeerrException && (e.code == 401 || e.code == 403) && auth == SeerrAuth.API_KEY -> SeerrException(e.code, "Seerr refused that API key.")
                e is SeerrException -> e
                e is org.json.JSONException -> SeerrException(0, "That address answered, but not like Seerr. Check the URL.")
                else -> e
            }
        }
        synchronized(lock) {
            forgetSession()
            publicSettings = null
            details.evictAll()
            seasonEpisodes.evictAll()
            ratingsCache.evictAll()
            statusOverrides.clear()
            prefs.seerrUrl = url
            prefs.seerrAuth = auth.id
            prefs.seerrLinkedAs = LinkHttp.linkedAs(me.displayName, url)
            secrets.put(SecretStore.SEERR_API_KEY, key)
            secrets.put(
                SecretStore.SEERR_SESSION,
                cookie?.let { (if (auth == SeerrAuth.PLEX) tokenTag(prefs.activeToken) else LOCAL_TAG) + "\n" + it }
            )
            user = sessionTag() to me
        }
        Log.i(TAG, "Linked Seerr (${auth.id})")
        return me
    }

    /** Unlink: forgets the URL, key, session and everything cached from that server. */
    fun unlink() = synchronized(lock) {
        forgetSession()
        secrets.remove(SecretStore.SEERR_API_KEY, SecretStore.SEERR_SESSION)
        prefs.seerrUrl = null
        prefs.seerrAuth = null
        prefs.seerrLinkedAs = null
        publicSettings = null
        details.evictAll()
        seasonEpisodes.evictAll()
        ratingsCache.evictAll()
        statusOverrides.clear()
    }

    // ------------------- session -------------------

    private val auth: SeerrAuth get() = SeerrAuth.of(prefs.seerrAuth)

    private fun tokenTag(token: String) = Integer.toHexString(token.hashCode())

    /** Which session the cached [user] belongs to. */
    private fun sessionTag(): String = when (auth) {
        SeerrAuth.PLEX -> tokenTag(prefs.activeToken)
        SeerrAuth.LOCAL -> LOCAL_TAG
        SeerrAuth.API_KEY -> "key"
    }

    /** The session cookie for the active Plex token, signing in when there is none (PLEX), or the saved one (LOCAL). */
    private fun cookie(): String {
        val tag = sessionTag()
        secrets.get(SecretStore.SEERR_SESSION)?.let { saved ->
            if (saved.substringBefore('\n') == tag) return saved.substringAfter('\n')
        }
        if (auth == SeerrAuth.LOCAL) throw SeerrException(401, "Seerr signed you out. Link Seerr again in Settings › Connected services.")
        refused?.let { (t, at) -> if (t == tag && System.currentTimeMillis() - at < REFUSED_RETRY_MS) throw SeerrNotAUserException() }
        return synchronized(lock) {
            // Another call may have signed in while this one waited.
            secrets.get(SecretStore.SEERR_SESSION)?.takeIf { it.substringBefore('\n') == tag }?.substringAfter('\n')
                ?: signInPlex(base(), prefs.activeToken, tag).also { secrets.put(SecretStore.SEERR_SESSION, "$tag\n$it") }
        }
    }

    /** POST /auth/plex; returns the cookie header value. [tag] marks a refusal for the active token. */
    private fun signInPlex(url: String, token: String, tag: String?): String {
        val body = JSONObject().put("authToken", token).toString().toRequestBody(JSON)
        val req = Request.Builder().url("$url/api/v1/auth/plex").post(body).header("Accept", "application/json").build()
        PlexHttp.client.newCall(req).execute().use { res ->
            val text = res.body.string()
            if (res.code == 403) {
                if (tag != null) refused = tag to System.currentTimeMillis()
                throw SeerrNotAUserException()
            }
            if (res.code == 404) throw SeerrException(404, "That address answered, but not like Seerr. Check the URL.")
            if (!res.isSuccessful) throw SeerrException(res.code, errorMessage(text) ?: "Seerr sign-in failed (HTTP ${res.code})")
            val cookie = sessionCookie(res) ?: throw SeerrException(res.code, "Seerr didn't start a session")
            Log.i(TAG, "Signed in to Seerr")
            return cookie
        }
    }

    /** POST /auth/local; the password is used for this call only. */
    private fun signInLocal(url: String, email: String, password: String): String {
        val body = JSONObject().put("email", email).put("password", password).toString().toRequestBody(JSON)
        val req = Request.Builder().url("$url/api/v1/auth/local").post(body).header("Accept", "application/json").build()
        PlexHttp.client.newCall(req).execute().use { res ->
            val text = res.body.string()
            if (res.code == 401 || res.code == 403) {
                throw SeerrException(res.code, "Seerr didn't accept that email and password (or local sign-in is turned off).")
            }
            if (res.code == 404) throw SeerrException(404, "That address answered, but not like Seerr. Check the URL.")
            if (!res.isSuccessful) throw SeerrException(res.code, errorMessage(text) ?: "Seerr sign-in failed (HTTP ${res.code})")
            return sessionCookie(res) ?: throw SeerrException(res.code, "Seerr didn't start a session")
        }
    }

    /** connect.sid is the session; anything else Seerr sets (XSRF-TOKEN when CSRF protection is on) goes along too. */
    private fun sessionCookie(res: okhttp3.Response): String? =
        res.headers("Set-Cookie").map { it.substringBefore(';').trim() }.filter { '=' in it }
            .takeIf { it.isNotEmpty() }?.joinToString("; ")

    /** Forget the session (user switch, relink): the next call signs in again (Plex) or asks to relink (local). */
    fun forgetSession() {
        if (auth != SeerrAuth.API_KEY) secrets.remove(SecretStore.SEERR_SESSION)
        user = null
        refused = null
    }

    private fun Request.Builder.authorise(cookie: String?, apiKey: String?): Request.Builder = apply {
        if (apiKey != null) header("X-Api-Key", apiKey)
        if (cookie != null) {
            header("Cookie", cookie)
            cookie.split("; ").firstOrNull { it.startsWith("XSRF-TOKEN=") }
                ?.let { header("X-XSRF-TOKEN", URLDecoder.decode(it.substringAfter('='), "UTF-8")) }
        }
    }

    /** One GET with explicit credentials (linking, before anything is saved). */
    private fun rawGet(url: String, path: String, cookie: String?, apiKey: String?): String {
        val req = Request.Builder().url("$url/api/v1$path").header("Accept", "application/json").authorise(cookie, apiKey).build()
        PlexHttp.client.newCall(req).execute().use { res ->
            val text = res.body.string()
            if (!res.isSuccessful) throw SeerrException(res.code, errorMessage(text) ?: "Seerr error (HTTP ${res.code})")
            return text
        }
    }

    private fun call(method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val url = base()
        for (attempt in 0..1) {
            val apiKey = if (auth == SeerrAuth.API_KEY) {
                secrets.get(SecretStore.SEERR_API_KEY) ?: throw SeerrException(401, "The Seerr API key is missing. Link Seerr again in Settings › Connected services.")
            } else null
            val cookie = if (apiKey == null) cookie() else null
            val reqBody: RequestBody? = body?.toString()?.toRequestBody(JSON)
                ?: if (method == "POST") "".toRequestBody(JSON) else null
            val req = Request.Builder()
                .url("$url/api/v1$path")
                .method(method, reqBody)
                .header("Accept", "application/json")
                .authorise(cookie, apiKey)
                .build()
            val (code, text) = PlexHttp.client.newCall(req).execute().use { it.code to it.body.string() }
            if (code == 401 && attempt == 0 && auth == SeerrAuth.PLEX) {
                // The session expired (or Seerr restarted without its session store): sign in again once.
                forgetSession()
                continue
            }
            if (code == 401 && auth == SeerrAuth.LOCAL) {
                forgetSession()
                throw SeerrException(401, "Seerr signed you out. Link Seerr again in Settings › Connected services.")
            }
            if (code == 401 && auth == SeerrAuth.API_KEY) {
                throw SeerrException(401, "Seerr refused the API key. Link Seerr again in Settings › Connected services.")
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
        val tag = sessionTag()
        user?.let { (t, u) -> if (t == tag) return u }
        val u = parseUser(get("/auth/me"))
        user = tag to u
        return u
    }

    fun settings(): SeerrSettings {
        publicSettings?.let { return it }
        val req = Request.Builder().url("${base()}/api/v1/settings/public").header("Accept", "application/json").build()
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
    /** A title's details if they're cached already (no request). */
    fun cachedDetails(mediaType: String, tmdbId: Int): SeerrDetails? = details.get("$mediaType:$tmdbId")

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
            requests = info?.optJSONArray("requests").objects().mapNotNull { parseRequest(it, info) },
            certification = SeerrFormat.certification(j, mediaType == "movie"),
            directors = SeerrFormat.directors(j, mediaType == "movie"),
            cast = SeerrFormat.cast(j),
            trailerUrl = SeerrFormat.trailerUrl(j)
        )
        details.put(key, d)
        statusOverrides.remove(key)
        return d
    }

    /**
     * Rotten Tomatoes / IMDb scores; cached. Movies use `/ratingscombined` (RT + IMDb), else `/ratings` (RT only,
     * older Seerr). Null when Seerr has none (it answers 404 then).
     */
    fun ratings(mediaType: String, tmdbId: Int): SeerrRatings? {
        val key = "$mediaType:$tmdbId"
        ratingsCache.get(key)?.let { return it.takeIf { r -> !r.isEmpty } }
        val path = if (mediaType == "movie") "/movie/$tmdbId" else "/tv/$tmdbId"
        val attempts = if (mediaType == "movie") listOf("$path/ratingscombined", "$path/ratings") else listOf("$path/ratings")
        var result: SeerrRatings? = null
        for (p in attempts) {
            val r = try {
                SeerrFormat.ratings(get(p))
            } catch (e: SeerrException) {
                if (e.code == 404) null else throw e
            }
            if (r != null) { result = r; break }
        }
        ratingsCache.put(key, result ?: SeerrRatings(null, null, null))
        return result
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
