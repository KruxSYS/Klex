package com.example.plexsync

data class PlexSeason(
    val ratingKey: String,
    val title: String,
    val index: Int?
)

data class PlexEpisode(
    val ratingKey: String,
    val title: String,
    val seasonIndex: Int?,
    val episodeIndex: Int?,
    val thumb: String?,
    val isWatched: Boolean
)