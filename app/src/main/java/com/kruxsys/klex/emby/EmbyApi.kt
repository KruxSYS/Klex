package com.kruxsys.klex.emby

import com.kruxsys.klex.jellyfin.JellyfinApi
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.MbDialect

/**
 * Emby behind the screens' [com.kruxsys.klex.LibraryApi]. Emby is the ancestor of Jellyfin's API: the
 * JSON, the paging, `NameLessThan`, PlaybackInfo and the session reports are the same, so this is
 * [JellyfinApi] with Emby's routes, `/emby` base path and `X-Emby-*` headers ([MbDialect.EMBY]): user-scoped
 * `/Users/{id}/Views|Items|Items/Resume|Items/Latest|PlayedItems`, Next Up with `LegacyNextUp=true`, no
 * `/MediaSegments` (intro/credits are chapter MarkerTypes), subtitles without the `/0/` segment.
 */
class EmbyApi(userId: String, client: JellyfinClient) : JellyfinApi(userId, client, MbDialect.EMBY)
