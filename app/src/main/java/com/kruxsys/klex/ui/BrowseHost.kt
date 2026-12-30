package com.kruxsys.klex.ui

import com.kruxsys.klex.tautulli.TautulliClient
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.link.Linker
import androidx.fragment.app.Fragment
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.Backend
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexSection
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.downloads.DownloadController
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.seerr.SeerrApi
import com.kruxsys.klex.sources.SourceState
import com.kruxsys.klex.sync.HostRow

/** What the browse screens (fragments) need from the activity that hosts them. */
interface BrowseHost {
    val api: LibraryApi
    val prefs: AppPrefs

    /** The current server, with its working baseUrl; null until servers have loaded. */
    val server: PlexServer?
    val servers: List<PlexServer>
    val sections: List<PlexSection>

    /** Seerr (Discover): requests as whoever is watching. */
    val seerr: SeerrApi

    /** The linked Tautulli (Activity). */
    val tautulli: TautulliClient

    /** In a room as a client: the host picks what plays. */
    val isRoomClient: Boolean

    /** The title a [PageScreen] shows in the touch bar changed. */
    fun barChanged()

    fun openDetails(item: PlexItem)
    fun openLibrary(section: PlexSection)

    /** A Seerr title's page (Discover), over the current screen like Details. */
    fun openSeerrDetails(mediaType: String, tmdbId: Int)

    /** Titles with a cast member (a Role's [actorId]), else a search for [name]; over the current screen like Details. */
    fun openPersonSearch(name: String, actorId: String?, serverId: String? = null)

    /** Settings (from a screen's "set this up" state). */
    fun openSettings()

    /** A watch-party server is set (Settings › Watch party); without one, rooms can't be hosted or joined. */
    val hasSyncServer: Boolean

    /** The "Link Seerr / Tautulli" screen, over the current one like Details. */
    fun openLink(service: LinkService)

    /** Checks and saves a link to [service] (the link screen and its phone page use the same one). */
    fun linker(service: LinkService): Linker

    /**
     * Play [ratingKey] from [startPosMs] (no prompt; the caller already chose resume or start), on the server
     * [serverId] (a [PlexItem.serverId]); null = the current server. [about] names it while it loads.
     */
    fun play(ratingKey: String, startPosMs: Long, serverId: String? = null, about: ItemTitle? = null)

    /** The server an item (or a section, a copy) belongs to: its [PlexItem.serverId], else the current one. */
    fun serverById(id: String?): PlexServer?

    /** Every signed-in source and how loading it went (Settings › Sources, Home's per-source errors). */
    val sourceStates: List<SourceState>

    /** Every library of every source that loaded, in source order (each with its [PlexSection.serverId]). */
    val allSections: List<PlexSection>

    /** Load [id]'s server and libraries again (its Retry). */
    fun retrySource(id: String)

    /** Settings › Sources: sign in to another Plex / Jellyfin / Emby (restarts the library when done). */
    fun addSource(kind: Backend)

    /** Settings › Sources: sign out of one source; the others stay (none left: back to sign-in). */
    fun signOutSource(id: String)

    fun showMessage(text: String)

    /** A single-choice list in the right-hand side panel. */
    fun showOptions(title: String, options: List<PanelOption>, onPick: (Int) -> Unit)

    /**
     * A list to tick in the side panel: picking a row ticks or unticks it (rows not [ChecklistRow.enabled]
     * stay as they are), an "All" row ticks every enabled one, and the top row, labelled by [action] for
     * what's ticked, hands the ticked rows to [onDone]. Starts with [selected] ticked.
     */
    fun showChecklist(
        title: String,
        rows: List<ChecklistRow>,
        selected: Set<Int>,
        action: (Set<Int>) -> String,
        onDone: (Set<Int>) -> Unit
    )

    /** A card's options (OK held, or a long press): mark watched / unwatched. */
    fun showItemActions(target: ItemActionTarget)

    fun switchServer(server: PlexServer)

    /** Why there's no server to browse (plex.tv or the server unreachable); null while connecting or connected. */
    val connectionError: String?

    /** No server to browse because plex.tv or every server is unreachable: only downloads work. */
    val isOffline: Boolean

    /** Downloads for offline viewing: starting them and each one's actions (the engine is behind it). */
    val downloads: DownloadController

    /** The Downloads screen (a top-level screen, like a rail pick). */
    fun openDownloads()

    /** Play the download [id] from its local copy, from [startMs]. */
    fun playDownload(id: String, startMs: Long)

    /** Try plex.tv, or the chosen server, again after [connectionError]. */
    fun retryConnection()

    /** Signs out of every source, back to sign-in. */
    fun signOut()

    /**
     * A Plex account is signed in: Plex-only features (Downloads, Activity, Home users, the connection
     * picker, Seerr's Play on Plex) are offered, for Plex items. 2.6's `isJellyfin` meant "no Plex".
     */
    val hasPlex: Boolean

    /** Plex Home: pick who's watching (PIN when needed); a switch restarts the library as that user. */
    fun showUserPicker()

    /** Something changed on the Settings screen: apply what's in use right away (player, screen, effects). */
    fun settingsChanged()

    /** The in-app updater (Settings › Updates). */
    val updates: com.kruxsys.klex.update.UpdateController

    // ------------------- sync (Sync screen) -------------------
    val syncStatus: SyncStatus
    fun startHosting()
    fun refreshRooms()
    fun joinRoom(key: String)
    fun leaveRoom()
}

/** What a card's options act on; a show or season covers all its episodes. */
data class ItemActionTarget(
    val ratingKey: String,
    val title: String,
    val type: String,
    val watched: Boolean,
    val partlyWatched: Boolean,
    /** The item's server ([PlexItem.serverId]); null = the current one. */
    val serverId: String? = null,
    /** A merged item's other copies: Mark watched / unwatched applies to every copy. */
    val copies: List<PlexItem> = emptyList()
)

/** A row in an options list; [header] makes it a section title that can't be picked or focused. */
data class PanelOption(
    val label: String,
    val sub: String? = null,
    /** The current one of a list of choices. */
    val checked: Boolean = false,
    val header: Boolean = false,
    /** A setting that is on or off, shown as a switch; null for any other row. */
    val switch: Boolean? = null,
    /** A tick that isn't a choice (an episode that is there): the row looks like the others. */
    val ticked: Boolean = false,
    /** More about it under [sub], in full. */
    val note: String? = null
)

/** A row of [BrowseHost.showChecklist]; [sub] says why a row that isn't [enabled] can't be ticked. */
data class ChecklistRow(val label: String, val sub: String? = null, val enabled: Boolean = true)

/** Snapshot of the sync state for the Sync screen. */
data class SyncStatus(
    val mode: String,          // "none" / "host" / "client"
    val roomKey: String?,
    val statusLine: String,
    val clientCount: Int,
    val rooms: List<HostRow>,
    val channelName: String? = null,
    /** The Plex server whose rooms are listed (rooms are scoped by server). */
    val serverName: String? = null,
    /** The sync server couldn't verify our Plex access (plain words), or null. */
    val authError: String? = null
)

/** Screens that want to refresh (e.g. progress) or refocus when playback stops. */
interface PlaybackAwareScreen {
    fun onPlaybackStopped(lastRatingKey: String?)
}

/** Screens that handle BACK themselves before being closed (e.g. stepping focus up a level); true when consumed. */
interface BackAwareScreen {
    fun onBackPressed(): Boolean
}

/** Screens that show the connection state while there's no server (Home): called when it fails or retries. */
interface ConnectionAwareScreen {
    fun onConnectionChanged()
}

/** Screens that show the connected Plex server (Settings), refreshed when a connection attempt ends. */
interface ServerAwareScreen {
    fun onServerChanged()
}

/**
 * Screens that show more than one source (Home, a merged library, Settings › Sources): a source finished
 * loading, failed or came back. They update in place (never moving focus).
 */
interface SourcesAwareScreen {
    fun onSourcesChanged()
}

/** Screens that refresh when the sync state or room list changes. */
interface SyncAwareScreen {
    fun onSyncChanged()
}

/**
 * A page opened from another screen (Details, a Seerr title, a link form, a person). On touch the bar above it holds
 * the way back and [barTitle], shown while [showsBarTitle]: a page with its own heading waits until that has
 * scrolled away. Call [BrowseHost.barChanged] when either changes.
 */
interface PageScreen {
    val barTitle: CharSequence?
    val showsBarTitle: Boolean get() = true
}

/**
 * Screens that have to re-lay themselves when the window changes size or orientation.
 *
 * ✅ The activity keeps orientation and screen size in configChanges (it owns the player and the sync
 * socket, which a recreation would drop), so nothing re-inflates on a phone rotation and the one-shot
 * doOnLayout that sized each grid never runs again. Screens with a column count recompute it here.
 */
interface ResizeAwareScreen {
    fun onScreenResized()
}

val Fragment.browseHost: BrowseHost get() = requireActivity() as BrowseHost
