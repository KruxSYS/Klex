package com.kruxsys.klex

data class PlexSeason(
    val ratingKey: String,
    val title: String,
    val index: Int?,
    val thumb: String? = null,
    val leafCount: Int? = null,
    val viewedLeafCount: Int? = null
)

data class PlexEpisode(
    val ratingKey: String,
    val title: String,
    val seasonIndex: Int?,
    val episodeIndex: Int?,
    val thumb: String?,
    val isWatched: Boolean,
    val durationMs: Long? = null,
    val viewOffsetMs: Long = 0L,
    val summary: String? = null,
    /** When it was last watched (epoch seconds): a merged show shows the newest copy's state. */
    val lastViewedAt: Long? = null
) {
    /** Resume progress 0..1 for a partly watched episode, null otherwise. */
    val progress: Float?
        get() {
            val dur = durationMs ?: return null
            if (dur <= 0L || viewOffsetMs <= 0L) return null
            return (viewOffsetMs.toFloat() / dur).coerceIn(0f, 1f)
        }
}
