package com.kruxsys.klex.downloads

import android.util.Log
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexPlayback
import com.kruxsys.klex.PlexServer

/**
 * Tells Plex what was watched offline, once its server is reachable again: a scrobble for anything played to
 * 90 %, otherwise a `stopped` timeline at the position reached (Plex's resume point). Best effort: a report that
 * can't be delivered stays queued for the next contact. Blocking (call on IO).
 */
object ProgressSync {
    private const val TAG = "PlexDownloads"

    /** Sends the queued reports of the downloads on [servers]; returns how many went out. */
    fun flush(engine: KlexDownloads, api: PlexApi, clientId: String, servers: List<PlexServer>): Int {
        var sent = 0
        for (r in engine.store.all()) {
            val report = r.pendingReport ?: continue
            val server = servers.firstOrNull { it.clientIdentifier == r.serverId } ?: continue
            val ok = try {
                if (report.scrobble) {
                    api.setWatched(server.baseUrl, server.accessToken, r.ratingKey, true)
                    true
                } else {
                    val session = PlexPlayback.sessionIdForRatingKey(r.ratingKey)
                    PlexPlayback.sendTimeline(
                        serverBaseUrl = server.baseUrl,
                        token = server.accessToken,
                        clientId = clientId,
                        sessionId = session,
                        ratingKey = r.ratingKey,
                        state = "stopped",
                        timeMs = report.posMs,
                        durationMs = report.durMs
                    ).also { PlexPlayback.clearSession(r.ratingKey) }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Offline progress for ${r.ratingKey} not delivered yet: ${t.javaClass.simpleName}")
                false
            }
            if (!ok) continue
            // Only the report that was sent is cleared; a newer one made meanwhile stays.
            engine.store.update(r.id) { if (it.pendingReport == report) it.copy(pendingReport = null) else it }
            sent++
        }
        if (sent > 0) {
            Log.i(TAG, "Sent $sent offline progress report(s) to Plex")
            engine.notifyChanged()
        }
        return sent
    }
}
