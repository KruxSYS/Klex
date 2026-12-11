package com.kruxsys.klex

import android.content.Context
import androidx.core.content.edit
import com.kruxsys.klex.playback.NightMode
import com.kruxsys.klex.sources.Source
import com.kruxsys.klex.sources.SourceMigration
import com.kruxsys.klex.sync.SyncUrl
import com.kruxsys.klex.ui.common.CardSizes

/** Viewer preferences, in the same "plex" SharedPreferences as the sign-in token. */
class AppPrefs(context: Context) {
    private val sp = context.getSharedPreferences("plex", Context.MODE_PRIVATE)
    private val appContext = context.applicationContext

    // ------------------- media server: Plex or Jellyfin -------------------

    // ------------------------------------------------------------------ sources (2.7.0)

    /**
     * Everything signed in, in the user's order (the first is the preferred source when merging).
     * [com.kruxsys.klex.sources.Source]; written by sign-in and Settings › Sources; migrated from 2.6.x by
     * [migrateSources].
     */
    var sources: List<Source>
        get() = Source.listFromJson(sp.getString(KEY_SOURCES, null))
        set(value) = sp.edit { putString(KEY_SOURCES, Source.listToJson(value)) }

    val hasPlexSource: Boolean get() = sources.any { it.isPlex } && activeToken.isNotBlank()

    /** Anything to browse: at least one source with its token. */
    fun hasSignIn(): Boolean = sources.any { tokenFor(it) != null }

    /** A source's token: Plex's active token, else the Keystore-encrypted one; null when it is gone. */
    fun tokenFor(source: Source): String? =
        if (source.isPlex) activeToken.takeIf { it.isNotBlank() }
        else com.kruxsys.klex.link.SecretStore(appContext).get(SECRET_SOURCE_TOKEN_PREFIX + source.id)?.takeIf { it.isNotBlank() }

    /** A Jellyfin/Emby sign-in: token encrypted, the source added (or replaced, signing in to it again). */
    fun addMediaBrowserSource(source: Source, token: String) {
        com.kruxsys.klex.link.SecretStore(appContext).put(SECRET_SOURCE_TOKEN_PREFIX + source.id, token)
        sources = Source.withSource(sources, source)
        source.url?.let { url -> sp.edit { putString(KEY_LAST_MB_URL_PREFIX + source.kind.name.lowercase(), url) } }
    }

    /** Plex signed in (its token is already in `plexToken`): Plex becomes a source. */
    fun addPlexSource() {
        sources = Source.withSource(sources, Source.plex())
    }

    /** Forget one source: its token and entry. Plex also drops its tokens and Home user; others stay. */
    fun removeSource(id: String) {
        val src = sources.firstOrNull { it.id == id } ?: return
        if (src.isPlex) signOut() else com.kruxsys.klex.link.SecretStore(appContext).put(SECRET_SOURCE_TOKEN_PREFIX + id, null)
        sources = sources.filterNot { it.id == id }
        preferredSources = preferredSources.filterNot { it == id }
    }

    /** Settings › Sources › Move up / down: the list order (which is also the fallback merge order). */
    fun moveSource(id: String, delta: Int) {
        sources = Source.moved(sources, id, delta)
    }

    /** The last Jellyfin / Emby address typed, kept after a sign-out to prefill the field. */
    fun lastServerUrl(kind: Backend): String? = when (kind) {
        Backend.JELLYFIN -> sp.getString(KEY_LAST_MB_URL_PREFIX + "jellyfin", null) ?: sp.getString(KEY_JF_URL, null)
        Backend.EMBY -> sp.getString(KEY_LAST_MB_URL_PREFIX + "emby", null)
        Backend.PLEX -> null
    }

    /**
     * Merged libraries (Settings › Merge libraries). ✅ Unset = on as soon as 2+ sources are signed in;
     * a choice the user made is kept.
     */
    var mergeLibraries: Boolean
        get() = if (sp.contains(KEY_MERGE)) sp.getBoolean(KEY_MERGE, true) else sources.size >= 2
        set(value) = sp.edit { putBoolean(KEY_MERGE, value) }

    /**
     * Settings › Preferred source: source ids tried first when a title is on several (in order); empty =
     * the best quality copy ([com.kruxsys.klex.merge.CopyChooser]).
     */
    var preferredSources: List<String>
        get() = sp.getString(KEY_PREFERRED_SOURCES, null)?.split(',')?.filter { it.isNotBlank() }.orEmpty()
        set(value) = sp.edit { if (value.isEmpty()) remove(KEY_PREFERRED_SOURCES) else putString(KEY_PREFERRED_SOURCES, value.joinToString(",")) }

    /**
     * Once, on the first 2.7.0 start: the 2.6.x sign-in (Plex, or the one Jellyfin server) becomes the
     * first source ([SourceMigration]). The Jellyfin token moves to its source's slot; the old slot is
     * cleared only after the new one reads back.
     */
    fun migrateSources() {
        val store = com.kruxsys.klex.link.SecretStore(appContext)
        val result = SourceMigration.migrate(
            SourceMigration.Snapshot(
                hasSources = sp.contains(KEY_SOURCES),
                backend = sp.getString(KEY_BACKEND, null),
                hasPlexToken = activeToken.isNotBlank(),
                jellyfinUrl = sp.getString(KEY_JF_URL, null),
                jellyfinUserId = sp.getString(KEY_JF_USER_ID, null),
                jellyfinUserName = sp.getString(KEY_JF_USER_NAME, null),
                jellyfinServerId = sp.getString(KEY_JF_SERVER_ID, null),
                jellyfinServerName = sp.getString(KEY_JF_SERVER_NAME, null),
                hasJellyfinToken = !store.get(SECRET_JELLYFIN_TOKEN).isNullOrBlank()
            )
        ) ?: return
        result.moveJellyfinTokenTo?.let { id ->
            val token = store.get(SECRET_JELLYFIN_TOKEN)
            if (!token.isNullOrBlank()) {
                store.put(SECRET_SOURCE_TOKEN_PREFIX + id, token)
                if (store.get(SECRET_SOURCE_TOKEN_PREFIX + id) == token) store.put(SECRET_JELLYFIN_TOKEN, null)
            }
        }
        sources = result.sources
        android.util.Log.i("KlexSources", "migrated to sources: ${result.sources.joinToString { it.kind.name }.ifEmpty { "none" }}")
    }

    /** Roll on to the next episode when one ends (host or solo only). */
    var autoPlayNext: Boolean
        get() = sp.getBoolean(KEY_AUTO_NEXT, true)
        set(value) = sp.edit { putBoolean(KEY_AUTO_NEXT, value) }

    var autoSkipIntro: Boolean
        get() = sp.getBoolean(KEY_SKIP_INTRO, false)
        set(value) = sp.edit { putBoolean(KEY_SKIP_INTRO, value) }

    var autoSkipCredits: Boolean
        get() = sp.getBoolean(KEY_SKIP_CREDITS, false)
        set(value) = sp.edit { putBoolean(KEY_SKIP_CREDITS, value) }

    /** Subtitles start off (webui DEFAULT_PREFS.subsOn) until the viewer turns them on. */
    var subtitlesOn: Boolean
        get() = sp.getBoolean(KEY_SUBS_ON, false)
        set(value) = sp.edit { putBoolean(KEY_SUBS_ON, value) }

    /** Language of the subtitles last picked (PlexStream.languageKey), reused for the next item. */
    var subtitleLanguage: String?
        get() = sp.getString(KEY_SUBS_LANG, null)
        set(value) = sp.edit { putString(KEY_SUBS_LANG, value) }

    /** Language of the audio track last picked, reused when the next item has it. */
    var audioLanguage: String?
        get() = sp.getString(KEY_AUDIO_LANG, null)
        set(value) = sp.edit { putString(KEY_AUDIO_LANG, value) }

    /** Transcode quality (playback.Qualities id, same ids as webui prefs.qualityId); "auto" lets Plex decide. */
    var qualityId: String
        get() = sp.getString(KEY_QUALITY, null) ?: "auto"
        set(value) = sp.edit { putString(KEY_QUALITY, value) }

    /**
     * Cap quality while on mobile data. ✅ Only ever true on a phone: off Wi-Fi, Original/Auto would
     * try to direct play the source file over cellular. The cap is a ceiling, not a replacement - a
     * lower choice is left alone (see Qualities.capped).
     */
    var limitOnMobile: Boolean
        get() = sp.getBoolean(KEY_MOBILE_LIMIT, true)
        set(value) = sp.edit { putBoolean(KEY_MOBILE_LIMIT, value) }

    /** The ceiling used while [limitOnMobile] and the connection is metered. */
    var mobileQualityId: String
        get() = sp.getString(KEY_MOBILE_QUALITY, null) ?: "t_720"
        set(value) = sp.edit { putString(KEY_MOBILE_QUALITY, value) }

    /**
     * Send Dolby/DTS audio untouched over HDMI (for a receiver). Off by default: passthrough audio
     * can't be volume-controlled on the device, so it is decoded or converted by Plex instead.
     */
    var audioPassthrough: Boolean
        get() = sp.getBoolean(KEY_PASSTHROUGH, false)
        set(value) = sp.edit { putBoolean(KEY_PASSTHROUGH, value) }

    /** Seconds LEFT (controls hidden), ⏪ and the remote's rewind key skip back. */
    var skipBackSec: Int
        get() = sp.getInt(KEY_SKIP_BACK, 10)
        set(value) = sp.edit { putInt(KEY_SKIP_BACK, value) }

    /** Seconds RIGHT (controls hidden), ⏩ and the remote's fast-forward key skip forward. */
    var skipForwardSec: Int
        get() = sp.getInt(KEY_SKIP_FORWARD, 30)
        set(value) = sp.edit { putInt(KEY_SKIP_FORWARD, value) }

    /** Settings > Card size: index into ui.common.CardSizes, for every screen and library without its own. */
    var cardSize: Int
        get() = sp.getInt(KEY_CARD_SIZE, CardSizes.DEFAULT)
        set(value) = sp.edit { putInt(KEY_CARD_SIZE, value) }

    /** A library's own card size (its Size chip), or null to follow Settings. */
    fun libraryCardSize(sectionKey: String): Int? =
        if (sp.contains(KEY_CARD_SIZE_PREFIX + sectionKey)) sp.getInt(KEY_CARD_SIZE_PREFIX + sectionKey, CardSizes.DEFAULT) else null

    fun setLibraryCardSize(sectionKey: String, index: Int?) = sp.edit {
        if (index == null) remove(KEY_CARD_SIZE_PREFIX + sectionKey) else putInt(KEY_CARD_SIZE_PREFIX + sectionKey, index)
    }

    /** Player > HDR: off plays HDR titles as SDR (no direct play; Plex converts them). */
    var hdrEnabled: Boolean
        get() = sp.getBoolean(KEY_HDR, true)
        set(value) = sp.edit { putBoolean(KEY_HDR, value) }

    /** Settings > Image cache size, in MB; the image loader reads it when the app starts. */
    var imageCacheMb: Int
        get() = sp.getInt(KEY_IMAGE_CACHE_MB, 250)
        set(value) = sp.edit { putInt(KEY_IMAGE_CACHE_MB, value) }

    // ------------------- downloads -------------------

    /** Settings > Downloads > Storage limit in GB; 0 = no limit (downloads.StorageLimit). */
    var downloadLimitGb: Int
        get() = sp.getInt(KEY_DOWNLOAD_LIMIT, 0)
        set(value) = sp.edit { putInt(KEY_DOWNLOAD_LIMIT, value) }

    /** Download only on Wi-Fi or Ethernet (Media3 NETWORK_UNMETERED). */
    var downloadUnmeteredOnly: Boolean
        get() = sp.getBoolean(KEY_DOWNLOAD_UNMETERED, true)
        set(value) = sp.edit { putBoolean(KEY_DOWNLOAD_UNMETERED, value) }

    /** How many downloads run at once (1–3). */
    var downloadParallel: Int
        get() = sp.getInt(KEY_DOWNLOAD_PARALLEL, 1).coerceIn(1, 3)
        set(value) = sp.edit { putInt(KEY_DOWNLOAD_PARALLEL, value.coerceIn(1, 3)) }

    /**
     * The downloads folder, chosen once (downloads.DownloadPaths): the media cache can't move afterwards.
     * Not a viewer setting, so Reset settings and Sign out leave it.
     */
    var downloadRoot: String?
        get() = sp.getString(KEY_DOWNLOAD_ROOT, null)
        set(value) = sp.edit { putString(KEY_DOWNLOAD_ROOT, value) }

    /** Bytes of every download that has finished on this device, deleted ones included ("downloaded to date"). */
    var downloadedBytesTotal: Long
        get() = sp.getLong(KEY_DOWNLOADED_TOTAL, 0L)
        set(value) = sp.edit { putLong(KEY_DOWNLOADED_TOTAL, value) }

    /** True once the notification permission has been asked for (Android 13+), so it's asked only once. */
    var askedNotificationPermission: Boolean
        get() = sp.getBoolean(KEY_ASKED_NOTIFICATIONS, false)
        set(value) = sp.edit { putBoolean(KEY_ASKED_NOTIFICATIONS, value) }

    /** Settings > Playback buffer: Large buffers up to 60 s ahead and keeps 15 s back (PlaybackBufferControl). */
    var largePlaybackBuffer: Boolean
        get() = sp.getBoolean(KEY_LARGE_BUFFER, false)
        set(value) = sp.edit { putBoolean(KEY_LARGE_BUFFER, value) }

    /** Seconds the player controls stay up without a key press. */
    var controlsHideSec: Int
        get() = sp.getInt(KEY_CONTROLS_HIDE, 5)
        set(value) = sp.edit { putInt(KEY_CONTROLS_HIDE, value) }

    /**
     * Settings > Controls hide after as the user chose it, or null if they never did. ✅ Touch and TV have
     * different defaults (playback.touch.ControlsAutoHide), so "unset" is the key being absent - never
     * "equals 5", or a deliberate 5 on a phone would turn into 3.
     */
    val controlsHideSecOrNull: Int?
        get() = if (sp.contains(KEY_CONTROLS_HIDE)) sp.getInt(KEY_CONTROLS_HIDE, 5) else null

    /** Let the TV's screensaver start while nothing is playing. Off (default) keeps the screen on in the app. */
    var allowScreensaver: Boolean
        get() = sp.getBoolean(KEY_SCREENSAVER, false)
        set(value) = sp.edit { putBoolean(KEY_SCREENSAVER, value) }

    /** Settings › Updates: look for a new Klex once a day (on by default). */
    var autoUpdateCheck: Boolean
        get() = sp.getBoolean(KEY_AUTO_UPDATE, true)
        set(value) = sp.edit { putBoolean(KEY_AUTO_UPDATE, value) }

    /** When the update feed was last read successfully (0 = never); paces the automatic check. */
    var lastUpdateCheckMs: Long
        get() = sp.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) = sp.edit { putLong(KEY_LAST_UPDATE_CHECK, value) }

    /** "Skip this version": the versionCode the automatic check stays quiet about (0 = none). */
    var skippedUpdateCode: Long
        get() = sp.getLong(KEY_SKIPPED_UPDATE, 0L)
        set(value) = sp.edit { putLong(KEY_SKIPPED_UPDATE, value) }

    /**
     * The versionCode that was running when an update went to the installer (0 = none). An installed update
     * kills the app, so the next start compares it with the running version to say "Updated to …".
     */
    var updateFromCode: Long
        get() = sp.getLong(KEY_UPDATE_FROM, 0L)
        set(value) = sp.edit { putLong(KEY_UPDATE_FROM, value) }

    /** Play the file itself when the device can (Original / Auto quality); off always uses Plex's transcoder. */
    var allowDirectPlay: Boolean
        get() = sp.getBoolean(KEY_DIRECT_PLAY, true)
        set(value) = sp.edit { putBoolean(KEY_DIRECT_PLAY, value) }

    /** How a partly watched card or episode starts (ResumeMode). */
    var resumeMode: String
        get() = sp.getString(KEY_RESUME_MODE, null) ?: ResumeMode.DEFAULT
        set(value) = sp.edit { putString(KEY_RESUME_MODE, value) }

    /** Subtitle size index into playback.SubtitleSizes (1 = medium). */
    var subtitleSize: Int
        get() = sp.getInt(KEY_SUBTITLE_SIZE, 1)
        set(value) = sp.edit { putInt(KEY_SUBTITLE_SIZE, value) }

    /** Name others see in a watch party; null uses the device model. */
    var roomName: String?
        get() = sp.getString(KEY_ROOM_NAME, null)
        set(value) = sp.edit { if (value.isNullOrBlank()) remove(KEY_ROOM_NAME) else putString(KEY_ROOM_NAME, value) }

    /** In a room, show the other devices' positions on the player's timeline (markers and a line of times). */
    var showRoomTimeline: Boolean
        get() = sp.getBoolean(KEY_ROOM_TIMELINE, true)
        set(value) = sp.edit { putBoolean(KEY_ROOM_TIMELINE, value) }

    /** Show room chat as messages over the video. */
    var showRoomChat: Boolean
        get() = sp.getBoolean(KEY_ROOM_CHAT, true)
        set(value) = sp.edit { putBoolean(KEY_ROOM_CHAT, value) }

    /** Show direct play / transcode, resolution, codecs and dropped frames under the title while the controls are up. */
    var showStreamInfo: Boolean
        get() = sp.getBoolean(KEY_STREAM_INFO, false)
        set(value) = sp.edit { putBoolean(KEY_STREAM_INFO, value) }

    /** Player volume boost in dB (0 = off), applied on the device. */
    var volumeBoostDb: Int
        get() = sp.getInt(KEY_VOLUME_BOOST, 0)
        set(value) = sp.edit { putInt(KEY_VOLUME_BOOST, value) }

    /** Night mode: how much the picture is darkened while playing, 0 (off) to 90 percent. Subtitles stay bright. */
    var nightDimPercent: Int
        get() = sp.getInt(KEY_NIGHT_DIM, 0).coerceIn(0, NightMode.MAX_PERCENT)
        set(value) = sp.edit { putInt(KEY_NIGHT_DIM, value.coerceIn(0, NightMode.MAX_PERCENT)) }

    /**
     * The audio and subtitles last picked while watching a show, keyed by the show's ratingKey; an
     * episode starts with these before the global languages. Null when nothing was picked for it.
     */
    fun showTracks(showKey: String): ShowTracks? {
        val raw = sp.getString(KEY_SHOW_TRACKS_PREFIX + showKey, null) ?: return null
        val parts = raw.split('|')
        if (parts.size != 3) return null
        return ShowTracks(parts[0].ifBlank { null }, parts[1] == "1", parts[2].ifBlank { null })
    }

    fun setShowTracks(showKey: String, tracks: ShowTracks) = sp.edit {
        putString(
            KEY_SHOW_TRACKS_PREFIX + showKey,
            listOf(tracks.audioLanguage.orEmpty(), if (tracks.subtitlesOn) "1" else "0", tracks.subtitleLanguage.orEmpty()).joinToString("|")
        )
    }

    /** Picture fit: 0 fit, 1 zoom, 2 stretch (playback/PictureFit). */
    var pictureFit: Int
        get() = sp.getInt(KEY_PICTURE_FIT, 0)
        set(value) = sp.edit { putInt(KEY_PICTURE_FIT, value) }

    /** Subtitle look for subtitles the player draws: 0 the device's caption style, then playback/SubtitleStyles. */
    var subtitleStyle: Int
        get() = sp.getInt(KEY_SUBTITLE_STYLE, 0)
        set(value) = sp.edit { putInt(KEY_SUBTITLE_STYLE, value) }

    /** Subtitle text colour (playback/SubtitleStyles.COLORS); not used with the device's caption style. */
    var subtitleColor: Int
        get() = sp.getInt(KEY_SUBTITLE_COLOR, 0)
        set(value) = sp.edit { putInt(KEY_SUBTITLE_COLOR, value) }

    /** Vocal boost level: 0 off, 1 low, 2 medium, 3 high. */
    var vocalBoost: Int
        get() = sp.getInt(KEY_VOCAL_BOOST, 0)
        set(value) = sp.edit { putInt(KEY_VOCAL_BOOST, value) }

    /** Fold 5.1/7.1 down to stereo on the device (and turn passthrough off while it's on). */
    var stereoDownmix: Boolean
        get() = sp.getBoolean(KEY_STEREO, false)
        set(value) = sp.edit { putBoolean(KEY_STEREO, value) }

    /** Settings > Audio sync: the default for every title without its own value (ms, positive = sound later). */
    var defaultAudioDelayMs: Int
        get() = sp.getInt(KEY_AUDIO_DELAY_DEFAULT, 0)
        set(value) = sp.edit { putInt(KEY_AUDIO_DELAY_DEFAULT, value) }

    /** Audio sync for one title: its own value if one was picked in the player, else the default. */
    /** Subtitle sync for one title (ms, positive = later); only subtitle files beside the video move. */
    fun subtitleDelayMs(ratingKey: String): Int = sp.getInt(KEY_SUBTITLE_DELAY_PREFIX + ratingKey, 0)

    fun setSubtitleDelayMs(ratingKey: String, ms: Int) = sp.edit {
        if (ms == 0) remove(KEY_SUBTITLE_DELAY_PREFIX + ratingKey) else putInt(KEY_SUBTITLE_DELAY_PREFIX + ratingKey, ms)
    }

    fun audioDelayMs(ratingKey: String): Int = sp.getInt(KEY_AUDIO_DELAY_PREFIX + ratingKey, defaultAudioDelayMs)

    fun hasTitleAudioDelay(ratingKey: String): Boolean = sp.contains(KEY_AUDIO_DELAY_PREFIX + ratingKey)

    /** Picking the default for a title forgets the title's own value, so later changes to the default reach it. */
    fun setAudioDelayMs(ratingKey: String, ms: Int) {
        val default = defaultAudioDelayMs
        sp.edit { if (ms == default) remove(KEY_AUDIO_DELAY_PREFIX + ratingKey) else putInt(KEY_AUDIO_DELAY_PREFIX + ratingKey, ms) }
    }

    /**
     * True for the first [MENU_HINT_LAUNCHES] launches (counting this one): the "Press ◀ or BACK for
     * the menu" hint. The rail is always on screen, so after that it's noise over the hero.
     */
    fun takeMenuHint(): Boolean {
        val shown = sp.getInt(KEY_MENU_HINTS, 0)
        if (shown >= MENU_HINT_LAUNCHES) return false
        sp.edit { putInt(KEY_MENU_HINTS, shown + 1) }
        return true
    }

    /** clientIdentifier of the server to open at start. */
    var lastServerId: String?
        get() = sp.getString(KEY_LAST_SERVER, null)
        set(value) = sp.edit { putString(KEY_LAST_SERVER, value) }

    /**
     * Settings › Plex connection: only https to Plex servers (default; the token never goes over plain http).
     * Off, http is used when no https connection answers. Not a viewer setting: Reset keeps it.
     */
    var secureConnectionsOnly: Boolean
        get() = sp.getBoolean(KEY_SECURE_ONLY, true)
        set(value) = sp.edit { putBoolean(KEY_SECURE_ONLY, value) }

    /** The connection uri chosen for server [serverId], or null for Automatic. Reset keeps it. */
    fun serverEndpoint(serverId: String): String? = sp.getString(KEY_ENDPOINT_PREFIX + serverId, null)

    fun setServerEndpoint(serverId: String, uri: String?) = sp.edit {
        if (uri.isNullOrBlank()) remove(KEY_ENDPOINT_PREFIX + serverId) else putString(KEY_ENDPOINT_PREFIX + serverId, uri)
    }

    /** Both connection settings, as [PlexApi.fetchServers] takes them. */
    fun connectionPolicy(): ConnectionPolicy = ConnectionPolicy(
        secureOnly = secureConnectionsOnly,
        pins = sp.all.mapNotNull { (k, v) ->
            if (k.startsWith(KEY_ENDPOINT_PREFIX) && v is String && v.isNotBlank()) k.removePrefix(KEY_ENDPOINT_PREFIX) to v else null
        }.toMap()
    )

    fun signOut() = sp.edit {
        remove("plexToken")
        remove(KEY_ACCOUNT_TOKEN)
        remove(KEY_HOME_USER_ID)
        remove(KEY_HOME_USER_TITLE)
    }

    /** The token everything uses: the account owner's, or a Plex Home user's after a switch. */
    var activeToken: String
        get() = sp.getString("plexToken", "").orEmpty()
        set(value) = sp.edit { putString("plexToken", value) }

    /** The account owner's token, kept aside for switching users; null until the first switch. */
    var accountToken: String?
        get() = sp.getString(KEY_ACCOUNT_TOKEN, null)
        set(value) = sp.edit { if (value == null) remove(KEY_ACCOUNT_TOKEN) else putString(KEY_ACCOUNT_TOKEN, value) }

    /** The Plex Home user in use (id and name); null for the account owner. */
    var homeUserId: String?
        get() = sp.getString(KEY_HOME_USER_ID, null)
        set(value) = sp.edit { if (value == null) remove(KEY_HOME_USER_ID) else putString(KEY_HOME_USER_ID, value) }

    var homeUserTitle: String?
        get() = sp.getString(KEY_HOME_USER_TITLE, null)
        set(value) = sp.edit { if (value == null) remove(KEY_HOME_USER_TITLE) else putString(KEY_HOME_USER_TITLE, value) }

    /** The linked Seerr's base URL (no /api/v1), or null when none is linked. */
    var seerrUrl: String?
        get() = sp.getString(KEY_SEERR_URL, null)
        set(value) = sp.edit { if (value == null) remove(KEY_SEERR_URL) else putString(KEY_SEERR_URL, value) }

    /** How Seerr is signed in to (seerr.SeerrAuth id). The key and session themselves are in link.SecretStore. */
    var seerrAuth: String?
        get() = sp.getString(KEY_SEERR_AUTH, null)
        set(value) = sp.edit { if (value == null) remove(KEY_SEERR_AUTH) else putString(KEY_SEERR_AUTH, value) }

    /** "name @ host" of the linked Seerr, for Settings › Connected services. */
    var seerrLinkedAs: String?
        get() = sp.getString(KEY_SEERR_LINKED_AS, null)
        set(value) = sp.edit { if (value == null) remove(KEY_SEERR_LINKED_AS) else putString(KEY_SEERR_LINKED_AS, value) }

    /** The linked Tautulli: its base URL (or the proxy script's URL), or null when none is linked. */
    var tautulliUrl: String?
        get() = sp.getString(KEY_TAUTULLI_URL, null)
        set(value) = sp.edit { if (value == null) remove(KEY_TAUTULLI_URL) else putString(KEY_TAUTULLI_URL, value) }

    /** tautulli.TautulliClient.MODE_API_KEY or MODE_PROXY. The API key itself is in link.SecretStore. */
    var tautulliMode: String?
        get() = sp.getString(KEY_TAUTULLI_MODE, null)
        set(value) = sp.edit { if (value == null) remove(KEY_TAUTULLI_MODE) else putString(KEY_TAUTULLI_MODE, value) }

    /** "Tautulli (server) @ host", for Settings › Connected services. */
    var tautulliLinkedAs: String?
        get() = sp.getString(KEY_TAUTULLI_LINKED_AS, null)
        set(value) = sp.edit { if (value == null) remove(KEY_TAUTULLI_LINKED_AS) else putString(KEY_TAUTULLI_LINKED_AS, value) }

    /**
     * The watch-party server (ws:// or wss://); "" when none is set. Until it's changed in Settings it's
     * the build's default (BuildConfig.SYNC_SERVER_URL, from the KRUXSYS_SYNC_URL Gradle property).
     */
    var syncServerUrl: String
        get() = if (sp.contains(KEY_SYNC_URL)) sp.getString(KEY_SYNC_URL, "").orEmpty() else BuildConfig.SYNC_SERVER_URL
        set(value) = sp.edit { putString(KEY_SYNC_URL, value) }

    /** Back to the build's default sync server. */
    fun resetSyncServerUrl() = sp.edit { remove(KEY_SYNC_URL) }

    /**
     * Once per install (2.1.1, again in 2.1.2): a stored sync address that is blank or a retired server
     * ([SyncUrl.isStale]) is removed, so the build default (wss://klex.kruxsys.com) applies. Klex 2.0.0
     * had no default, so a blank or old address could be stored and silently win over it. A custom
     * address someone set on purpose is kept.
     */
    fun migrateSyncServerUrl() {
        if (sp.getBoolean(KEY_SYNC_URL_MIGRATED, false)) return
        val stored = if (sp.contains(KEY_SYNC_URL)) sp.getString(KEY_SYNC_URL, "") else null
        sp.edit {
            if (stored != null && SyncUrl.isStale(stored)) {
                remove(KEY_SYNC_URL)
                android.util.Log.i(com.kruxsys.klex.sync.SyncProtocol.TAG, "sync server setting reset to the default (was ${if (stored.isBlank()) "blank" else "a retired server"})")
            }
            putBoolean(KEY_SYNC_URL_MIGRATED, true)
        }
    }

    /** Every viewer setting back to its default, including per-title audio sync. Sign-in and server stay. */
    fun resetViewerSettings() = sp.edit {
        VIEWER_KEYS.forEach(::remove)
        sp.all.keys.filter { it.startsWith(KEY_AUDIO_DELAY_PREFIX) || it.startsWith(KEY_CARD_SIZE_PREFIX) || it.startsWith(KEY_SHOW_TRACKS_PREFIX) ||
                it.startsWith(KEY_SUBTITLE_DELAY_PREFIX) }.forEach(::remove)
    }

    private companion object {
        const val KEY_AUTO_NEXT = "autoPlayNext"
        const val KEY_SKIP_INTRO = "autoSkipIntro"
        const val KEY_SKIP_CREDITS = "autoSkipCredits"
        const val KEY_LAST_SERVER = "lastServerId"
        const val KEY_SECURE_ONLY = "secureConnectionsOnly"
        const val KEY_ENDPOINT_PREFIX = "serverEndpoint_"
        const val KEY_MENU_HINTS = "menuHintsShown"
        const val MENU_HINT_LAUNCHES = 3
        const val KEY_SUBS_ON = "subtitlesOn"
        const val KEY_SUBS_LANG = "subtitleLanguage"
        const val KEY_AUDIO_LANG = "audioLanguage"
        const val KEY_QUALITY = "qualityId"
        const val KEY_MOBILE_LIMIT = "limitOnMobile"
        const val KEY_MOBILE_QUALITY = "mobileQualityId"
        const val KEY_PASSTHROUGH = "audioPassthrough"
        const val KEY_SKIP_BACK = "skipBackSec"
        const val KEY_SKIP_FORWARD = "skipForwardSec"
        const val KEY_VOLUME_BOOST = "volumeBoostDb"
        const val KEY_VOCAL_BOOST = "vocalBoost"
        const val KEY_STEREO = "stereoDownmix"
        const val KEY_NIGHT_DIM = "nightDimPercent"
        const val KEY_SHOW_TRACKS_PREFIX = "showTracks_"
        const val KEY_ACCOUNT_TOKEN = "plexAccountToken"
        const val KEY_BACKEND = "backend"
        const val KEY_JF_URL = "jellyfinUrl"
        const val KEY_JF_USER_ID = "jellyfinUserId"
        const val KEY_JF_USER_NAME = "jellyfinUserName"
        const val KEY_JF_SERVER_ID = "jellyfinServerId"
        const val KEY_JF_SERVER_NAME = "jellyfinServerName"
        const val SECRET_JELLYFIN_TOKEN = "jellyfinToken"
        const val SECRET_SOURCE_TOKEN_PREFIX = "token."
        const val KEY_SOURCES = "sources_v1"
        const val KEY_MERGE = "mergeLibraries"
        const val KEY_PREFERRED_SOURCES = "preferredSources"
        const val KEY_LAST_MB_URL_PREFIX = "lastServerUrl_"
        const val KEY_HOME_USER_ID = "homeUserId"
        const val KEY_HOME_USER_TITLE = "homeUserTitle"
        const val KEY_SEERR_URL = "seerrUrl"
        const val KEY_SEERR_AUTH = "seerrAuth"
        const val KEY_SEERR_LINKED_AS = "seerrLinkedAs"
        const val KEY_TAUTULLI_URL = "tautulliUrl"
        const val KEY_SYNC_URL = "syncServerUrl"
        // ✅ 212: runs again on installs that already ran the 2.1.1 pass, to drop krex.kruxsys.com.
        const val KEY_SYNC_URL_MIGRATED = "syncServerUrlMigrated212"
        const val KEY_TAUTULLI_MODE = "tautulliMode"
        const val KEY_TAUTULLI_LINKED_AS = "tautulliLinkedAs"
        const val KEY_SUBTITLE_DELAY_PREFIX = "subtitleDelay_"
        const val KEY_PICTURE_FIT = "pictureFit"
        const val KEY_SUBTITLE_STYLE = "subtitleStyle"
        const val KEY_SUBTITLE_COLOR = "subtitleColor"
        const val KEY_AUDIO_DELAY_PREFIX = "audioDelay_"
        const val KEY_AUDIO_DELAY_DEFAULT = "defaultAudioDelayMs"
        const val KEY_HDR = "hdrEnabled"
        const val KEY_ROOM_TIMELINE = "showRoomTimeline"
        const val KEY_IMAGE_CACHE_MB = "imageCacheMb"
        const val KEY_LARGE_BUFFER = "largePlaybackBuffer"
        const val KEY_CARD_SIZE = "cardSize"
        const val KEY_CARD_SIZE_PREFIX = "cardSize_"
        const val KEY_CONTROLS_HIDE = "controlsHideSec"
        const val KEY_SCREENSAVER = "allowScreensaver"
        const val KEY_AUTO_UPDATE = "autoUpdateCheck"
        const val KEY_LAST_UPDATE_CHECK = "lastUpdateCheckMs"
        const val KEY_SKIPPED_UPDATE = "skippedUpdateCode"
        const val KEY_UPDATE_FROM = "updateFromCode"
        const val KEY_DIRECT_PLAY = "allowDirectPlay"
        const val KEY_RESUME_MODE = "resumeMode"
        const val KEY_SUBTITLE_SIZE = "subtitleSize"
        const val KEY_ROOM_NAME = "roomName"
        const val KEY_ROOM_CHAT = "showRoomChat"
        const val KEY_STREAM_INFO = "showStreamInfo"
        const val KEY_DOWNLOAD_LIMIT = "downloadLimitGb"
        const val KEY_DOWNLOAD_UNMETERED = "downloadUnmeteredOnly"
        const val KEY_DOWNLOAD_PARALLEL = "downloadParallel"
        const val KEY_DOWNLOAD_ROOT = "downloadRoot"
        const val KEY_DOWNLOADED_TOTAL = "downloadedBytesTotal"
        const val KEY_ASKED_NOTIFICATIONS = "askedNotificationPermission"

        val VIEWER_KEYS = listOf(
            KEY_AUTO_NEXT, KEY_SKIP_INTRO, KEY_SKIP_CREDITS, KEY_SUBS_ON, KEY_SUBS_LANG, KEY_AUDIO_LANG, KEY_QUALITY,
            KEY_PASSTHROUGH, KEY_SKIP_BACK, KEY_SKIP_FORWARD, KEY_VOLUME_BOOST, KEY_VOCAL_BOOST, KEY_STEREO,
            KEY_CONTROLS_HIDE, KEY_SCREENSAVER, KEY_AUTO_UPDATE, KEY_SKIPPED_UPDATE, KEY_DIRECT_PLAY, KEY_RESUME_MODE, KEY_SUBTITLE_SIZE,
            KEY_ROOM_NAME, KEY_ROOM_CHAT, KEY_STREAM_INFO, KEY_AUDIO_DELAY_DEFAULT, KEY_CARD_SIZE,
            KEY_IMAGE_CACHE_MB, KEY_LARGE_BUFFER, KEY_HDR, KEY_ROOM_TIMELINE, KEY_NIGHT_DIM,
            KEY_PICTURE_FIT, KEY_SUBTITLE_STYLE, KEY_SUBTITLE_COLOR,
            KEY_DOWNLOAD_LIMIT, KEY_DOWNLOAD_UNMETERED, KEY_DOWNLOAD_PARALLEL
        )
    }
}

/** Settings > Partly watched titles. */
object ResumeMode {
    /** Continue Watching resumes; a partly watched episode asks. */
    const val DEFAULT = "default"
    const val ASK = "ask"
    const val RESUME = "resume"
    const val START = "start"
}

/** A show's remembered tracks (AppPrefs.showTracks); language keys as PlexStream.languageKey. */
data class ShowTracks(val audioLanguage: String?, val subtitlesOn: Boolean, val subtitleLanguage: String?)

/** A Jellyfin sign-in's public part: where, who, and which server (its `Id`, the rooms' `jf:` scope). */
data class JellyfinAccount(
    val url: String,
    val userId: String,
    val userName: String,
    val serverId: String,
    val serverName: String
) {
    /** The id rooms and the image cache use for this server: `jf:<ServerId>` (never collides with Plex's). */
    val clientIdentifier: String get() = "jf:$serverId"
}
