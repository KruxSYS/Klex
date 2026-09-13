package com.example.plexsync.playback

import com.example.plexsync.PlexApi
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Finds the episode after the one playing, prefetched as playback starts so Next is instant. */
class NextEpisodeResolver(
    private val api: PlexApi,
    private val scope: CoroutineScope
) {
    private var prefetchJob: Job? = null
    private var resolvedFor: String? = null
    private var resolvedNext: String? = null

    fun prefetch(server: PlexServer, meta: PlexPlaybackMeta) {
        prefetchJob?.cancel()
        resolvedFor = null
        resolvedNext = null
        if (meta.type.lowercase() != "episode") return

        prefetchJob = scope.launch {
            try {
                val next = withContext(Dispatchers.IO) { resolve(server, meta) }
                resolvedNext = next
                resolvedFor = meta.ratingKey
            } catch (c: CancellationException) {
                throw c
            } catch (_: Throwable) {
                // Next will look it up again.
            }
        }
    }

    /** The next episode's ratingKey, using the prefetched answer when it belongs to [currentRatingKey]. */
    suspend fun nextFor(server: PlexServer, currentRatingKey: String): String? {
        val prefetched = resolvedNext.takeIf { resolvedFor == currentRatingKey }
        return prefetched ?: withContext(Dispatchers.IO) {
            resolve(server, api.fetchPlaybackMeta(server.baseUrl, server.accessToken, currentRatingKey))
        }
    }

    /**
     * The episode after this one: next in its season, otherwise the first episode of the next
     * season that has any. Never rolls into specials (season 0). Mirrors webui findNextEpisode.
     * Blocking; call on Dispatchers.IO.
     */
    private fun resolve(server: PlexServer, meta: PlexPlaybackMeta): String? {
        if (meta.type.lowercase() != "episode") return null
        val seasonKey = meta.parentRatingKey ?: return null

        val eps = api.fetchEpisodes(server.baseUrl, server.accessToken, seasonKey)
        val idx = eps.indexOfFirst { it.ratingKey == meta.ratingKey }
        if (idx >= 0 && idx + 1 < eps.size) return eps[idx + 1].ratingKey
        val curIndex = meta.index
        if (idx < 0 && curIndex != null) {
            eps.firstOrNull { (it.episodeIndex ?: -1) > curIndex }?.let { return it.ratingKey }
        }

        val showKey = meta.grandparentRatingKey ?: return null
        val curSeason = meta.parentIndex ?: 0
        val laterSeasons = api.fetchSeasons(server.baseUrl, server.accessToken, showKey)
            .filter { s -> (s.index ?: 0) > 0 && (s.index ?: 0) > curSeason }
            .sortedBy { it.index }
        for (season in laterSeasons) {
            api.fetchEpisodes(server.baseUrl, server.accessToken, season.ratingKey)
                .firstOrNull()
                ?.let { return it.ratingKey }
        }
        return null
    }
}
