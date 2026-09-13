package com.example.plexsync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.widget.TextView
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch


class ShowPickerActivity : AppCompatActivity() {


    companion object {
        const val EXTRA_SERVER_BASEURL = "serverBaseUrl"
        const val EXTRA_SERVER_TOKEN = "serverToken"
        const val EXTRA_SHOW_RATINGKEY = "showRatingKey"
        const val EXTRA_SHOW_TITLE = "showTitle"

        // ✅ Restore previously picked (preferred)
        const val EXTRA_RESTORE_SEASON_RATINGKEY = "restoreSeasonRatingKey"
        const val EXTRA_RESTORE_EPISODE_RATINGKEY = "restoreEpisodeRatingKey"

        // ✅ results
        const val RESULT_SEASON_RATINGKEY = "seasonRatingKey"
        const val RESULT_EPISODE_RATINGKEY = "episodeRatingKey"
    }


    private lateinit var titleTv: TextView
    private lateinit var subtitleTv: TextView
    private lateinit var seasonsList: RecyclerView
    private lateinit var episodesList: RecyclerView

    private lateinit var seasonsAdapter: PickListAdapter
    private lateinit var episodesAdapter: PickListAdapter

    private lateinit var api: PlexApi

    private lateinit var serverBaseUrl: String
    private lateinit var serverToken: String
    private lateinit var showRatingKey: String
    private lateinit var showTitle: String

    private var restoreEpisodeRatingKey: String? = null
    private var restoreSeasonRatingKey: String? = null
    // Keep last seasons so back can return to seasons view if you want later
    private var cachedSeasons: List<PlexSeason> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_show_picker)

        titleTv = findViewById(R.id.title)
        subtitleTv = findViewById(R.id.subtitle)
        seasonsList = findViewById(R.id.seasonsList)
        episodesList = findViewById(R.id.episodesList)

        serverBaseUrl = intent.getStringExtra(EXTRA_SERVER_BASEURL) ?: ""
        serverToken = intent.getStringExtra(EXTRA_SERVER_TOKEN) ?: ""
        showRatingKey = intent.getStringExtra(EXTRA_SHOW_RATINGKEY) ?: ""
        showTitle = intent.getStringExtra(EXTRA_SHOW_TITLE) ?: "Show"
        restoreEpisodeRatingKey = intent.getStringExtra(EXTRA_RESTORE_EPISODE_RATINGKEY)
        restoreSeasonRatingKey = intent.getStringExtra(EXTRA_RESTORE_SEASON_RATINGKEY)

        if (serverBaseUrl.isBlank() || serverToken.isBlank() || showRatingKey.isBlank()) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }

        titleTv.text = showTitle
        subtitleTv.text = "Loading seasons..."

        api = PlexApi(serverToken, PlexClientId.get(this))

        seasonsAdapter = PickListAdapter(emptyList())
        episodesAdapter = PickListAdapter(emptyList())

        seasonsList.layoutManager = LinearLayoutManager(this)
        seasonsList.adapter = seasonsAdapter

        episodesList.layoutManager = LinearLayoutManager(this)
        episodesList.adapter = episodesAdapter

        loadSeasons()

        // Default back cancels (we still consume BACK in dispatchKeyEvent below)
        onBackPressedDispatcher.addCallback(this) {
            setResult(Activity.RESULT_CANCELED)
            finish()
        }
    }

    private fun focusAt(rv: RecyclerView, pos: Int) {
        rv.post {
            rv.scrollToPosition(pos)
            rv.post {
                rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus()
                    ?: rv.requestFocus()
            }
        }
    }

    private fun focusFirst(rv: RecyclerView) = focusAt(rv, 0)

    private fun loadSeasons() {
        lifecycleScope.launch {
            try {
                val seasons = withContext(Dispatchers.IO) {
                    api.fetchSeasons(serverBaseUrl, serverToken, showRatingKey)
                }

                cachedSeasons = seasons

                if (seasons.isEmpty()) {
                    subtitleTv.text = "No seasons found"
                    return@launch
                }

                subtitleTv.text = "Select a season"

                // Build adapter rows
                seasonsAdapter.submit(
                    seasons.mapIndexed { index, s ->
                        val label = s.index?.let { "Season $it" } ?: s.title
                        PickRow(
                            title = label,
                            sub = "",
                            onPick = {
                                subtitleTv.text = "$label • Loading episodes..."
                                // when user manually chooses a season, we can treat that as restore base
                                restoreSeasonRatingKey = s.ratingKey
                                loadEpisodes(season = s, focusEpisodeRatingKey = restoreEpisodeRatingKey)
                            }
                        )
                    }
                )

                // If restore key exists, attempt to auto-select season + episode
                val seasonKey = restoreSeasonRatingKey
                val episodeKey = restoreEpisodeRatingKey

                if (!seasonKey.isNullOrBlank()) {
                    // ✅ fast path: we already know the season
                    val seasonIndex = seasons.indexOfFirst { it.ratingKey == seasonKey }.takeIf { it >= 0 } ?: 0
                    val season = seasons[seasonIndex]

                    focusAt(seasonsList, seasonIndex)

                    val label = season.index?.let { "Season $it" } ?: season.title
                    subtitleTv.text = "$label • Loading episodes..."
                    loadEpisodes(season = season, focusEpisodeRatingKey = episodeKey)
                } else if (!episodeKey.isNullOrBlank()) {
                    // fallback: old behavior (scan all seasons)
                    subtitleTv.text = "Restoring last episode..."
                    restoreToEpisode(seasons, episodeKey)
                } else {
                    focusFirst(seasonsList)
                }

            } catch (t: Throwable) {
                Log.e("ShowPicker", "loadSeasons failed", t)
                subtitleTv.text = "Failed to load seasons: ${t.message ?: "(no message)"}"
            }
        }
    }

    /**
     * Find which season contains restoreEpisodeRatingKey by scanning seasons' episode lists
     * using existing api.fetchEpisodes(season.ratingKey). No extra API methods needed.
     */
    private suspend fun restoreToEpisode(seasons: List<PlexSeason>, episodeRatingKey: String) {
        // Do the scan in IO
        val found = withContext(Dispatchers.IO) {
            var foundSeason: PlexSeason? = null
            var foundSeasonIndex = -1
            var foundEpisodes: List<PlexEpisode> = emptyList()
            var foundEpisodeIndex = -1

            for ((i, season) in seasons.withIndex()) {
                try {
                    val eps = api.fetchEpisodes(serverBaseUrl, serverToken, season.ratingKey)
                    val idx = eps.indexOfFirst { it.ratingKey == episodeRatingKey }
                    if (idx >= 0) {
                        foundSeason = season
                        foundSeasonIndex = i
                        foundEpisodes = eps
                        foundEpisodeIndex = idx
                        break
                    }
                } catch (t: Throwable) {
                    Log.w("ShowPicker", "restore scan failed for season=${season.ratingKey}", t)
                }
            }

            if (foundSeason != null && foundSeasonIndex >= 0 && foundEpisodeIndex >= 0) {
                RestoreHit(foundSeason!!, foundSeasonIndex, foundEpisodes, foundEpisodeIndex)
            } else {
                null
            }
        }

        if (found == null) {
            // Couldn’t find it (maybe removed, metadata changed, etc.)
            subtitleTv.text = "Select a season"
            focusFirst(seasonsList)
            return
        }

        // 1) Focus the correct season row (nice UX on TV)
        focusAt(seasonsList, found.seasonIndex)

        // 2) Load episodes for that season and focus the exact episode
        val seasonLabel = found.season.index?.let { "Season $it" } ?: found.season.title
        subtitleTv.text = "$seasonLabel • Select episode"

        // We already fetched the episodes during scan; use them directly to avoid refetch
        showEpisodesList(
            season = found.season,
            episodes = found.episodes,
            focusEpisodeIndex = found.episodeIndex
        )
    }

    private fun loadEpisodes(season: PlexSeason, focusEpisodeRatingKey: String?) {
        lifecycleScope.launch {
            try {
                val episodes = withContext(Dispatchers.IO) {
                    api.fetchEpisodes(serverBaseUrl, serverToken, season.ratingKey)
                }

                if (episodes.isEmpty()) {
                    subtitleTv.text = "No episodes found"
                    return@launch
                }

                val focusIdx =
                    if (!focusEpisodeRatingKey.isNullOrBlank())
                        episodes.indexOfFirst { it.ratingKey == focusEpisodeRatingKey }.takeIf { it >= 0 }
                    else null

                showEpisodesList(season, episodes, focusIdx)

            } catch (t: Throwable) {
                Log.e("ShowPicker", "loadEpisodes failed", t)
                subtitleTv.text = "Failed to load episodes: ${t.message ?: "(no message)"}"
            }
        }
    }
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            setResult(Activity.RESULT_CANCELED)
            finish()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }
    private fun showEpisodesList(
        season: PlexSeason,
        episodes: List<PlexEpisode>,
        focusEpisodeIndex: Int?
    ) {
        val seasonLabel = season.index?.let { "Season $it" } ?: season.title
        subtitleTv.text = "$seasonLabel • Select episode"

        episodesAdapter.submit(
            episodes.map { e ->
                val label = buildString {
                    if (e.isWatched) append("✓  ")

                    if (e.seasonIndex != null && e.episodeIndex != null) {
                        append("S%02dE%02d • ".format(e.seasonIndex, e.episodeIndex))
                    }
                    append(e.title)
                }
                PickRow(
                    title = label,
                    sub = "",
                    onPick = {
                        val data = Intent()
                            .putExtra(RESULT_SEASON_RATINGKEY, season.ratingKey)
                            .putExtra(RESULT_EPISODE_RATINGKEY, e.ratingKey)
                        setResult(Activity.RESULT_OK, data)
                        finish()
                    }
                )
            }
        )

        // Focus episodes automatically (restored episode if available)
        val idx = focusEpisodeIndex ?: 0
        focusAt(episodesList, idx)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            // Consume BACK fully here.
            if (event.action == KeyEvent.ACTION_UP) {
                setResult(Activity.RESULT_CANCELED)
                finish()
                overridePendingTransition(0, 0) // optional: avoids "pop" animations on TV
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private data class RestoreHit(
        val season: PlexSeason,
        val seasonIndex: Int,
        val episodes: List<PlexEpisode>,
        val episodeIndex: Int
    )

}
