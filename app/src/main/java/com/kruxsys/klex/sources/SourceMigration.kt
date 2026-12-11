package com.kruxsys.klex.sources

import com.kruxsys.klex.jellyfin.MbDialect

/**
 * 2.6.x → 2.7.0: one signed-in backend becomes the first entry of the sources list, so an existing
 * install keeps its sign-in and goes straight to Home with no new prompt. Pure; [com.kruxsys.klex.AppPrefs]
 * applies the result once (from [com.kruxsys.klex.KlexApp]).
 */
object SourceMigration {

    /** What a 2.6.x install has stored (no secrets: only whether the Jellyfin token is there). */
    data class Snapshot(
        /** The 2.7.0 list exists already: nothing to do. */
        val hasSources: Boolean,
        /** `backend` pref: "jellyfin", "plex" or absent (absent = Plex, as 2.5.0 read it). */
        val backend: String?,
        val hasPlexToken: Boolean,
        val jellyfinUrl: String?,
        val jellyfinUserId: String?,
        val jellyfinUserName: String?,
        val jellyfinServerId: String?,
        val jellyfinServerName: String?,
        val hasJellyfinToken: Boolean
    )

    data class Result(
        val sources: List<Source>,
        /** Copy the 2.5/2.6 Jellyfin token to this source's slot (then drop the old one once it reads back). */
        val moveJellyfinTokenTo: String? = null
    )

    /**
     * Null when there is nothing to migrate (already done). Otherwise the list to save: the backend that
     * was active, if it is signed in. ✅ The other backend's leftover sign-in is not added (that would merge
     * libraries the user never asked to see together); a still-valid Plex token is reused when they add
     * Plex later. A Jellyfin sign-in from before 2.5.0's server id existed (blank id) can't be scoped and
     * is left out: the user signs in again.
     */
    fun migrate(s: Snapshot): Result? {
        if (s.hasSources) return null
        val jellyfin = s.backend == "jellyfin"
        if (jellyfin) {
            val url = s.jellyfinUrl
            val user = s.jellyfinUserId
            val server = s.jellyfinServerId
            if (s.hasJellyfinToken && !url.isNullOrBlank() && !user.isNullOrBlank() && !server.isNullOrBlank()) {
                val src = Source.mediaBrowser(
                    MbDialect.JELLYFIN, url, user, s.jellyfinUserName ?: "Jellyfin user", server, s.jellyfinServerName ?: "Jellyfin"
                )
                return Result(listOf(src), moveJellyfinTokenTo = src.id)
            }
            return Result(emptyList())
        }
        return Result(if (s.hasPlexToken) listOf(Source.plex()) else emptyList())
    }
}
