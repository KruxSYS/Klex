package com.kruxsys.klex.playback

import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Finds the episode after the one playing, prefetched as playback starts so Next is instant. */
class NextEpisodeResolver(
    private val api: LibraryApi,
    private val scope: CoroutineScope
) {
    private var prefetchJob: Job? = null
    private var lookingFor: String? = null
    private var resolvedFor: String? = null
    private var resolvedNext: PlexEpisode? = null

    /** The answer for an episode is there: Next can be offered, or not. */
    var onResolved: (() -> Unit)? = null

    /** Looks up what follows [meta], once per item. */
    fun prefetch(server: PlexServer, meta: PlexPlaybackMeta) {
        if (lookingFor == meta.ratingKey) return
        clear()
        lookingFor = meta.ratingKey
        if (meta.type.lowercase() != "episode") return

        prefetchJob = scope.launch {
            for (wait in RETRY_AFTER_MS) {
                delay(wait)
                try {
                    val next = withContext(Dispatchers.IO) { resolve(server, meta) }
                    resolvedNext = next
                    resolvedFor = meta.ratingKey
                    onResolved?.invoke()
                    return@launch
                } catch (c: CancellationException) {
                    throw c
                } catch (_: Throwable) {
                    // Again in a moment; the end of the episode looks it up itself.
                }
            }
        }
    }

    fun clear() {
        prefetchJob?.cancel()
        lookingFor = null
        resolvedFor = null
        resolvedNext = null
    }

    /** What follows [ratingKey], when it is known already. */
    fun knownNext(ratingKey: String?): PlexEpisode? = resolvedNext.takeIf { ratingKey != null && resolvedFor == ratingKey }

    /** The next episode, using the prefetched answer when it belongs to [currentRatingKey]. */
    suspend fun nextFor(server: PlexServer, currentRatingKey: String): PlexEpisode? {
        // A prefetched "none" (series finale) is an answer too; it used to trigger a second lookup.
        if (resolvedFor == currentRatingKey) return resolvedNext
        return withContext(Dispatchers.IO) {
            resolve(server, api.fetchPlaybackMeta(server.baseUrl, server.accessToken, currentRatingKey))
        }
    }

    /** Blocking; call on Dispatchers.IO. */
    private fun resolve(server: PlexServer, meta: PlexPlaybackMeta): PlexEpisode? =
        nextEpisode(
            meta,
            episodesOf = { seasonKey -> api.fetchEpisodes(server.baseUrl, server.accessToken, seasonKey) },
            seasonsOf = { showKey -> api.fetchSeasons(server.baseUrl, server.accessToken, showKey) }
        )

    companion object {
        private val RETRY_AFTER_MS = longArrayOf(0L, 3_000L, 15_000L, 60_000L)

        /**
         * The episode after this one: next in its season, otherwise the first episode of the next
         * season that has any. Never rolls into specials (season 0). Mirrors webui findNextEpisode.
         */
        fun nextEpisode(
            meta: PlexPlaybackMeta,
            episodesOf: (seasonKey: String) -> List<PlexEpisode>,
            seasonsOf: (showKey: String) -> List<PlexSeason>
        ): PlexEpisode? {
            if (meta.type.lowercase() != "episode") return null
            val seasonKey = meta.parentRatingKey ?: return null

            val eps = episodesOf(seasonKey)
            val idx = eps.indexOfFirst { it.ratingKey == meta.ratingKey }
            if (idx >= 0 && idx + 1 < eps.size) return eps[idx + 1]
            val curIndex = meta.index
            if (idx < 0 && curIndex != null) {
                eps.firstOrNull { (it.episodeIndex ?: -1) > curIndex }?.let { return it }
            }

            val showKey = meta.grandparentRatingKey ?: return null
            val curSeason = meta.parentIndex ?: 0
            val laterSeasons = seasonsOf(showKey)
                .filter { s -> (s.index ?: 0) > 0 && (s.index ?: 0) > curSeason }
                .sortedBy { it.index }
            for (season in laterSeasons) {
                episodesOf(season.ratingKey)
                    .firstOrNull()
                    ?.let { return it }
            }
            return null
        }
    }
}
