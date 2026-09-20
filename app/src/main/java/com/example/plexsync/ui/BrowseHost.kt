package com.example.plexsync.ui

import androidx.fragment.app.Fragment
import com.example.plexsync.AppPrefs
import com.example.plexsync.PlexApi
import com.example.plexsync.PlexItem
import com.example.plexsync.PlexSection
import com.example.plexsync.PlexServer
import com.example.plexsync.sync.HostRow

/** What the browse screens (fragments) need from the activity that hosts them. */
interface BrowseHost {
    val api: PlexApi
    val prefs: AppPrefs

    /** The current server, with its working baseUrl; null until servers have loaded. */
    val server: PlexServer?
    val servers: List<PlexServer>
    val sections: List<PlexSection>

    /** In a room as a client: the host picks what plays. */
    val isRoomClient: Boolean

    fun openDetails(item: PlexItem)
    fun openLibrary(section: PlexSection)

    /** Play [ratingKey] from [startPosMs] (no prompt; the caller already chose resume or start). */
    fun play(ratingKey: String, startPosMs: Long)

    fun showMessage(text: String)

    /** A single-choice list in the right-hand side panel. */
    fun showOptions(title: String, options: List<PanelOption>, onPick: (Int) -> Unit)

    fun switchServer(server: PlexServer)
    fun signOut()

    /** Something changed on the Settings screen: apply what's in use right away (player, screen, effects). */
    fun settingsChanged()

    // ------------------- sync (Sync screen) -------------------
    val syncStatus: SyncStatus
    fun startHosting()
    fun refreshRooms()
    fun joinRoom(key: String)
    fun leaveRoom()
}

/** A row in an options list; [header] makes it a section title that can't be picked or focused. */
data class PanelOption(val label: String, val sub: String? = null, val checked: Boolean = false, val header: Boolean = false)

/** Snapshot of the sync state for the Sync screen. */
data class SyncStatus(
    val mode: String,          // "none" / "host" / "client"
    val roomKey: String?,
    val statusLine: String,
    val clientCount: Int,
    val rooms: List<HostRow>
)

/** Screens that want to refresh (e.g. progress) or refocus when playback stops. */
interface PlaybackAwareScreen {
    fun onPlaybackStopped(lastRatingKey: String?)
}

/** Screens that handle BACK themselves before being closed (e.g. stepping focus up a level); true when consumed. */
interface BackAwareScreen {
    fun onBackPressed(): Boolean
}

/** Screens that refresh when the sync state or room list changes. */
interface SyncAwareScreen {
    fun onSyncChanged()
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
