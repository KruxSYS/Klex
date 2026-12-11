package com.kruxsys.klex.sources

import com.kruxsys.klex.PlexSection
import com.kruxsys.klex.PlexServer

/** One source while the app runs: its server (once known), its libraries, and how loading it went. */
data class SourceState(
    val source: Source,
    /** The server browsed for it (Plex: the selected one); null until it has loaded once. */
    val server: PlexServer? = null,
    val sections: List<PlexSection> = emptyList(),
    val loading: Boolean = true,
    /** Why it can't be browsed right now (plain words), or null. */
    val error: String? = null
) {
    val ready: Boolean get() = server != null && error == null && !loading
}
