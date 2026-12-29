package com.kruxsys.klex

import android.net.Uri
import com.kruxsys.klex.playback.TrueHdDelivery
import android.os.Build
import java.net.URLEncoder
import java.net.HttpURLConnection
import java.net.URL
import com.kruxsys.klex.playback.PartSelection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object PlexPlayback {

    // ✅ sessionId MUST be stable per media (ratingKey) or you'll restart buffering constantly
    private val sessionByRatingKey = StableSessionIds(MAX_SESSIONS) { ratingKey ->
        "androidtv_${ratingKey}_${System.currentTimeMillis()}"
    }
    private const val TIMELINE_MIN_INTERVAL_MS = 1200L
    @Volatile private var lastTimelineAtMs: Long = 0L
    private const val MAX_SESSIONS = 256

    private fun getStableSessionId(ratingKey: String): String = sessionByRatingKey.getOrCreate(ratingKey)

    // Call this when you switch media (optional helper)
    fun clearSession(ratingKey: String) {
        sessionByRatingKey.remove(ratingKey)
    }

    /** For requests that must outlive the screen that started them (stop on exit, keepalive). */
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Stop the transcode session for [ratingKey] so the server stops burning CPU on it
     * (webui transcode.js stopTranscodeSession). The next play of that item gets a new session.
     */
    fun stopTranscode(serverBaseUrl: String, token: String, clientId: String, ratingKey: String) {
        val sessionId = sessionByRatingKey.remove(ratingKey) ?: return
        bgScope.launch { transcodeRequest(serverBaseUrl, "stop", token, clientId, sessionId) }
    }

    /** A timeline report that must be delivered even if the caller is torn down right after. */
    fun sendTimelineInBackground(
        serverBaseUrl: String,
        token: String,
        clientId: String,
        sessionId: String,
        ratingKey: String,
        state: String,
        timeMs: Long,
        durationMs: Long?
    ) {
        bgScope.launch {
            sendTimeline(
                serverBaseUrl = serverBaseUrl,
                token = token,
                clientId = clientId,
                sessionId = sessionId,
                ratingKey = ratingKey,
                state = state,
                timeMs = timeMs,
                durationMs = durationMs
            )
        }
    }

    /** What Plex decided to do with a transcode request: HTTP status (-1 = failed), and "copy"/"transcode" per track type. */
    data class TranscodeDecision(
        val httpCode: Int,
        val videoDecision: String? = null,
        val audioDecision: String? = null,
        /** `generalDecisionCode` / `transcodeDecisionCode`: 1xxx = fine, 2xxx and up = Plex can't (DecisionCheck). */
        val generalCode: Int? = null,
        val transcodeCode: Int? = null,
        /** Plex's explanation: `transcodeDecisionText`, else `generalDecisionText`. */
        val reasonText: String? = null,
        /** The subtitle Plex draws into the picture, whatever was asked for (see [PartSelection]). */
        val burnedSubtitleId: String? = null
    )

    /**
     * Ask Plex for the transcode decision for [startUrl]'s session. ✅ Required before start.m3u8:
     * Plex answers a start request with HTTP 400 unless a decision was requested for that session
     * first (the web player's buildPlayable always does this). Blocking; call on Dispatchers.IO.
     */
    /** The decision URL for a universal transcode start URL (`start.m3u8` or `start.mpd`). */
    fun decisionUrl(startUrl: String): String = startUrl.replace(Regex("""/start\.(m3u8|mpd)\?"""), "/decision?")

    /** The id of the subtitle a decision reply says will be burned in, or null. */
    fun burnedSubtitleId(decisionXml: String): String? =
        Regex("""<Stream\b[^>]*>""").findAll(decisionXml).map { it.value }
            .firstOrNull { """ streamType="3"""" in it && """ decision="burn"""" in it }
            ?.let { Regex(""" id="([^"]*)"""").find(it)?.groupValues?.get(1) }

    fun requestDecision(startUrl: Uri, clientId: String): TranscodeDecision {
        // start.m3u8 (HLS) or start.mpd (DASH, TrueHD passthrough): the same session's decision.
        val url = decisionUrl(startUrl.toString())
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 15000 // deciding to burn subtitles can take a few seconds
                setRequestProperty("Accept", "application/xml")
                setRequestProperty("X-Plex-Client-Identifier", clientId)
                setRequestProperty("X-Plex-Product", "Klex")
                setRequestProperty("X-Plex-Version", "1.0")
                setRequestProperty("X-Plex-Platform", "Android")
                setRequestProperty("X-Plex-Device", "AndroidTV")
            }
            try {
                val code = conn.responseCode
                // Drain and close so connections don't pile up.
                val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
                fun attr(name: String, tag: String = body) = Regex("""\b$name="([^"]*)"""").find(tag)?.groupValues?.get(1)
                // ✅ The XML reply has no videoDecision/audioDecision on <Media> (the web player's JSON does);
                // each <Stream> carries its own decision instead.
                fun streamDecision(type: Int) = Regex("""<Stream\b[^>]*>""").findAll(body).map { it.value }
                    .firstOrNull { attr("streamType", it) == type.toString() && attr("decision", it) != null }
                    ?.let { attr("decision", it) }
                val decision = TranscodeDecision(
                    code,
                    attr("videoDecision") ?: streamDecision(1),
                    attr("audioDecision") ?: streamDecision(2),
                    generalCode = attr("generalDecisionCode")?.toIntOrNull(),
                    transcodeCode = attr("transcodeDecisionCode")?.toIntOrNull(),
                    reasonText = attr("transcodeDecisionText") ?: attr("generalDecisionText"),
                    burnedSubtitleId = burnedSubtitleId(body)
                )
                if (code in 200..299 && decision.videoDecision == null && decision.audioDecision == null) {
                    android.util.Log.i("PlexPlayback", "Decision without track decisions: " + body.substringAfter("<Media", body).take(600))
                }
                // The output video Plex decided on (codec, bit depth, transfer): shows whether HDR off became SDR.
                val videoOut = Regex("""<Stream\b[^>]*>""").findAll(body).map { it.value }
                    .firstOrNull { attr("streamType", it) == "1" }
                    ?.let { s -> listOfNotNull(attr("codec", s), attr("bitDepth", s)?.let { "${it}bit" }, attr("colorTrc", s)).joinToString(" ") }
                // The output audio (codec, channels): shows whether Plex sent surround or its own stereo downmix.
                val audioOut = Regex("""<Stream[^>]*>""").findAll(body).map { it.value }
                    .firstOrNull { attr("streamType", it) == "2" && attr("selected", it) != "0" }
                    ?.let { s -> listOfNotNull(attr("codec", s), attr("channels", s)?.let { "${it}ch" }).joinToString(" ") }
                android.util.Log.i(
                    "PlexPlayback",
                    "Transcode decision $code: video=${decision.videoDecision} (${videoOut ?: "?"}) " +
                            "audio=${decision.audioDecision} (${audioOut ?: "?"}) " +
                            listOfNotNull(attr("generalDecisionText"), attr("transcodeDecisionText")).joinToString("; ")
                )
                decision
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            TranscodeDecision(-1)
        }
    }

    /** Plex reaps idle transcode sessions; a paused viewer needs this (webui startTranscodeKeepalive). */
    fun pingTranscode(serverBaseUrl: String, token: String, clientId: String, ratingKey: String) {
        val sessionId = sessionByRatingKey.get(ratingKey) ?: return
        bgScope.launch { transcodeRequest(serverBaseUrl, "ping", token, clientId, sessionId) }
    }

    private fun transcodeRequest(serverBaseUrl: String, action: String, token: String, clientId: String, sessionId: String) {
        val url = serverBaseUrl.trimEnd('/') + "/video/:/transcode/universal/$action" +
                "?session=" + URLEncoder.encode(sessionId, "UTF-8") +
                "&X-Plex-Client-Identifier=" + URLEncoder.encode(clientId, "UTF-8") +
                "&X-Plex-Token=" + URLEncoder.encode(token, "UTF-8")
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                setRequestProperty("X-Plex-Token", token)
                setRequestProperty("X-Plex-Client-Identifier", clientId)
            }
            try {
                val code = conn.responseCode
                // Drain and close so connections don't pile up.
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            // Best effort: if the server is unreachable the session dies with it anyway.
        }
    }

    /** The file itself; ExoPlayer reads it with range requests. */
    private fun buildDirectPlayUrl(serverBaseUrl: String, partKey: String, token: String): Uri {
        val base = serverBaseUrl.trimEnd('/')
        val key = if (partKey.startsWith("/")) partKey else "/$partKey"
        return Uri.parse("$base$key?X-Plex-Token=" + URLEncoder.encode(token, "UTF-8"))
    }

    private fun guessLocation(serverBaseUrl: String): String {
        val host = try {
            Uri.parse(serverBaseUrl).host ?: return "wan"
        } catch (_: Exception) {
            return "wan"
        }

        val parts = host.split(".")
        if (parts.size != 4) return "wan"

        val p0 = parts[0].toIntOrNull() ?: return "wan"
        val p1 = parts[1].toIntOrNull() ?: return "wan"

        val isPrivate =
            p0 == 10 ||
                    (p0 == 192 && p1 == 168) ||
                    (p0 == 172 && p1 in 16..31)

        return if (isPrivate) "lan" else "wan"
    }

    /**
     * Build a Plex universal transcode URL: HLS (start.m3u8), or DASH (start.mpd) when [protocol] is
     * [TrueHdDelivery.DASH] (TrueHD passthrough; Media3 can't read TrueHD in Plex's MPEG-TS).
     */
    private fun buildHlsTranscodeUrl(
        serverBaseUrl: String,
        ratingKey: String,
        token: String,
        sessionId: String,
        clientId: String,
        videoResolution: String? = null,
        maxVideoBitrateKbps: Int? = null,
        audioStreamId: String? = null,
        subtitleStreamId: String = "0",
        subtitles: String = "none",
        subtitleSize: Int = 75,
        profileExtra: String? = null,
        protocol: String = TrueHdDelivery.HLS
    ): Uri {
        val base = serverBaseUrl.trimEnd('/')
        val loc = guessLocation(serverBaseUrl)

        val platformVersion = Build.VERSION.RELEASE ?: "0"
        val model = (Build.MODEL ?: "AndroidTV").replace(" ", "%20")

        val mediaPath = "/library/metadata/$ratingKey"
        val encodedPath = URLEncoder.encode(mediaPath, "UTF-8")

        // ✅ Transcode defaults: directPlay=0, directStream=1
        val url =
            "$base/video/:/transcode/universal/start.${if (protocol == TrueHdDelivery.DASH) "mpd" else "m3u8"}" +
                    "?hasMDE=1" +
                    "&protocol=$protocol" +
                    "&path=$encodedPath" +
                    "&mediaIndex=0" +
                    "&partIndex=0" +
                    "&offset=0" +
                    "&fastSeek=1" +
                    "&copyts=1" +
                    "&directPlay=0" +
                    "&directStream=1" +
                    "&location=$loc" +
                    "&autoAdjustQuality=0" +                 // ✅ avoid quality flapping while testing
                    // Quality (webui transcode.js): no limit for Original/Auto, else resolution + bitrate cap.
                    (videoResolution?.let { "&videoResolution=$it" } ?: "") +
                    (maxVideoBitrateKbps?.let { "&maxVideoBitrate=$it" } ?: "") +
                    "&mediaBufferSize=102400" +              // ✅ helps some setups
                    "&subtitleSize=$subtitleSize" +
                    // ✅ Always say which tracks to use (webui transcode.js). Left out, Plex applies the
                    // account's language preferences: English subtitles forced on, "off" ignored.
                    "&subtitles=$subtitles" +
                    "&subtitleStreamID=$subtitleStreamId" +
                    "&autoAdjustSubtitle=0" +
                    (audioStreamId?.let { "&audioStreamID=$it" } ?: "") +
                    "&audioBoost=100" +
                    (profileExtra?.let { "&X-Plex-Client-Profile-Extra=" + URLEncoder.encode(it, "UTF-8") } ?: "") +
                    "&session=$sessionId" +
                    "&X-Plex-Session-Identifier=$sessionId" +
                    "&X-Plex-Client-Identifier=$clientId" +
                    "&X-Plex-Product=Klex" +
                    "&X-Plex-Version=1.0" +
                    "&X-Plex-Platform=Android" +
                    "&X-Plex-Platform-Version=$platformVersion" +
                    "&X-Plex-Device=AndroidTV" +
                    "&X-Plex-Model=$model" +
                    "&X-Plex-Token=$token"

        return Uri.parse(url)
    }

    fun sessionIdForRatingKey(ratingKey: String): String = getStableSessionId(ratingKey)

    fun sendTimeline(
        serverBaseUrl: String,
        token: String,
        clientId: String,
        sessionId: String,
        ratingKey: String,
        keyPath: String = "/library/metadata/$ratingKey",
        state: String,                 // "playing" | "paused" | "buffering" (Plex typically wants playing/paused)
        timeMs: Long,
        durationMs: Long? = null,
        playbackRate: Float = 1.0f,
        volume: Int = 100,
        isMuted: Boolean = false,
        debugTag: String = "PlexTimeline"
    ): Boolean {
        val base = serverBaseUrl.trimEnd('/')

        // Plex timeline endpoint
        // Common params Plex likes: ratingKey, key, state, time, duration, playQueueItemID (optional), machineIdentifier (optional)
        // We keep it minimal + consistent.
        val qs = StringBuilder().apply {
            // Some PMS versions silently ignore timeline updates without the provider identifier.
            append("identifier=com.plexapp.plugins.library")
            append("&ratingKey=").append(URLEncoder.encode(ratingKey, "UTF-8"))
            if (state == "stopped") append("&continuing=0")
            append("&key=").append(URLEncoder.encode(keyPath, "UTF-8"))
            append("&state=").append(URLEncoder.encode(state, "UTF-8"))
            append("&time=").append(timeMs.coerceAtLeast(0))
            durationMs?.let { append("&duration=").append(it.coerceAtLeast(0)) }

            // Player-ish info (helps Plex treat you like a real client)
            append("&playbackTime=").append(timeMs.coerceAtLeast(0))
            append("&playbackRate=").append(playbackRate)
            append("&volume=").append(volume.coerceIn(0, 100))
            append("&mute=").append(if (isMuted) "1" else "0")

            // Identity in query (optional). We also set headers below.
            append("&X-Plex-Client-Identifier=").append(URLEncoder.encode(clientId, "UTF-8"))
            append("&X-Plex-Session-Identifier=").append(URLEncoder.encode(sessionId, "UTF-8"))
            append("&X-Plex-Token=").append(URLEncoder.encode(token, "UTF-8"))
        }.toString()

        val urlStr = "$base/:/timeline?$qs"

        val now = android.os.SystemClock.uptimeMillis()
        // ✅ Never throttle the final "stopped" report: it is what saves the resume point.
        if (state != "stopped" && now - lastTimelineAtMs < TIMELINE_MIN_INTERVAL_MS) return true
        lastTimelineAtMs = now

        // Fire-and-forget; returns true if 2xx
        return try {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2500
                readTimeout = 2500
                instanceFollowRedirects = true

                setRequestProperty("Accept", "*/*")
                setRequestProperty("User-Agent", "Klex/2.1 (Android)")
                setRequestProperty("X-Plex-Token", token)

                setRequestProperty("X-Plex-Client-Identifier", clientId)
                setRequestProperty("X-Plex-Session-Identifier", sessionId)
                setRequestProperty("X-Plex-Product", "Klex")
                setRequestProperty("X-Plex-Version", "1.0")
                setRequestProperty("X-Plex-Platform", "Android")
                setRequestProperty("X-Plex-Platform-Version", Build.VERSION.RELEASE ?: "0")
                setRequestProperty("X-Plex-Device", "AndroidTV")
                setRequestProperty("X-Plex-Device-Name", Build.MODEL ?: "AndroidTV")
                setRequestProperty("X-Plex-Model", Build.MODEL ?: "AndroidTV")
            }

            try {
                val code = conn.responseCode

                // IMPORTANT: fully close the stream (and read a tiny bit) so connections don’t pile up
                val s = if (code in 200..299) conn.inputStream else conn.errorStream
                s?.use { stream ->
                    // drain a small amount (don’t allocate big buffers)
                    val buf = ByteArray(256)
                    while (true) {
                        val n = stream.read(buf)
                        if (n <= 0) break
                    }
                }

                code in 200..299
            } finally {
                // CRITICAL
                conn.disconnect()
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun fmtClock(ms: Long): String {
        var s = (ms / 1000L).coerceAtLeast(0L)
        val h = s / 3600
        s %= 3600
        val m = s / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    fun chooseBestUri(
        serverBaseUrl: String,
        token: String,
        meta: PlexPlaybackMeta,
        clientId: String,
        audioStreamId: String? = null,
        subtitleStreamId: String = "0",
        subtitles: String = "none",
        videoResolution: String? = null,
        maxVideoBitrateKbps: Int? = null,
        directPlay: Boolean = false,
        subtitleSize: Int = 75,
        profileExtra: String? = null,
        protocol: String = TrueHdDelivery.HLS
    ): Pair<Uri, String> {

        // Whether the device can play the file is PlaybackController's call (playback.DirectPlay).
        val partKey = meta.partKey
        if (directPlay && !partKey.isNullOrBlank()) {
            return buildDirectPlayUrl(serverBaseUrl, partKey, token) to "Direct play"
        }

        // ✅ Stable session per ratingKey
        val sessionId = getStableSessionId(meta.ratingKey)

        return buildHlsTranscodeUrl(
            serverBaseUrl = serverBaseUrl,
            ratingKey = meta.ratingKey,
            token = token,
            sessionId = sessionId,
            clientId = clientId,
            videoResolution = videoResolution,
            maxVideoBitrateKbps = maxVideoBitrateKbps,
            audioStreamId = audioStreamId,
            subtitleStreamId = subtitleStreamId,
            subtitles = subtitles,
            subtitleSize = subtitleSize,
            profileExtra = profileExtra,
            protocol = protocol
        ) to if (protocol == TrueHdDelivery.DASH) "Transcode (DASH)" else "Transcode (HLS)"
    }
}

/**
 * Transcode session ids, one per ratingKey, kept while it plays. ✅ Capped by dropping the oldest
 * entries: clearing the whole map at the cap also dropped the live session, so stopTranscode found
 * nothing to stop and the transcoder ran on until Plex reaped it.
 */
class StableSessionIds(private val max: Int, private val newId: (String) -> String) {
    // Access order, so the item being played is never the oldest.
    private val ids = LinkedHashMap<String, String>(16, 0.75f, true)

    @Synchronized
    fun getOrCreate(ratingKey: String): String {
        ids[ratingKey]?.let { return it }
        val id = newId(ratingKey)
        ids[ratingKey] = id
        val it = ids.keys.iterator()
        while (ids.size > max && it.hasNext()) {
            if (it.next() != ratingKey) it.remove()
        }
        return id
    }

    @Synchronized
    fun get(ratingKey: String): String? = ids[ratingKey]

    @Synchronized
    fun remove(ratingKey: String): String? = ids.remove(ratingKey)

    @Synchronized
    fun size(): Int = ids.size
}
