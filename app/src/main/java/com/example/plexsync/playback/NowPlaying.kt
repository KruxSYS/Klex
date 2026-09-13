package com.example.plexsync.playback

import com.example.plexsync.PlexPlaybackMeta

/** What the player is showing, as the UI and the host's room broadcast need it. */
class NowPlaying {
    var ratingKey: String? = null
        private set

    /** Lowercase Plex type: "movie", "episode", ... */
    var type: String? = null
        private set

    var title: String? = null
        private set

    var meta: PlexPlaybackMeta? = null
        private set

    val isEpisode: Boolean get() = type == "episode"

    fun set(ratingKey: String, meta: PlexPlaybackMeta, type: String?) {
        this.ratingKey = ratingKey
        this.meta = meta
        this.title = meta.title
        this.type = (type ?: meta.type).lowercase()
    }

    fun clear() {
        ratingKey = null
        type = null
        title = null
        meta = null
    }

    /** "Now Playing: Show • S01E02 • Episode" for episodes, "Now Playing: Title" otherwise. */
    fun line(): String {
        if (isEpisode) {
            val m = meta
            val series = m?.grandparentTitle ?: "(Unknown series)"
            val s = m?.parentIndex
            val e = m?.index
            val se = when {
                s != null && e != null -> "S%02dE%02d".format(s, e)
                s != null -> "S%02d".format(s)
                else -> null
            }
            val epTitle = m?.title ?: title ?: "(Unknown episode)"
            return if (se != null) "Now Playing: $series • $se • $epTitle" else "Now Playing: $series • $epTitle"
        }
        return "Now Playing: ${title ?: "(Unknown)"}"
    }
}
