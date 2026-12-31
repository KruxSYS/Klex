package com.kruxsys.klex

import com.kruxsys.klex.emby.EmbyApi
import com.kruxsys.klex.emby.EmbyAuth
import com.kruxsys.klex.jellyfin.MbDialect
import com.kruxsys.klex.merge.CopyChooser
import com.kruxsys.klex.sources.MergedLibraryApi
import com.kruxsys.klex.sources.ServerDirectory
import com.kruxsys.klex.sources.Source
import com.kruxsys.klex.sources.SourceRouter
import com.kruxsys.klex.sources.SourceState
import com.kruxsys.klex.ui.SourcesAwareScreen
import com.kruxsys.klex.jellyfin.JellyfinApi
import com.kruxsys.klex.jellyfin.JellyfinAuth
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.tautulli.TautulliClient
import com.kruxsys.klex.tautulli.TautulliLinker
import com.kruxsys.klex.link.LinkService
import com.kruxsys.klex.link.Linker
import com.kruxsys.klex.link.SecretStore
import com.kruxsys.klex.seerr.SeerrLinker
import com.kruxsys.klex.ui.common.ListLayoutManager
import com.kruxsys.klex.update.UpdateController
import com.kruxsys.klex.update.UpdatePolicy
import com.kruxsys.klex.ui.link.LinkServiceFragment
import android.animation.ValueAnimator
import android.graphics.Rect
import android.annotation.SuppressLint
import android.content.Intent
import android.app.PictureInPictureParams
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.util.Rational
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.animation.AnimationUtils
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import com.kruxsys.klex.ui.BackAwareScreen
import com.kruxsys.klex.ui.ConnectionAwareScreen
import com.kruxsys.klex.playback.AudioLabels
import com.kruxsys.klex.playback.AudioEffects
import com.kruxsys.klex.playback.Qualities
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.TimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.playback.DelayedSpinner
import com.kruxsys.klex.playback.EndOfItem
import com.kruxsys.klex.playback.Fader
import com.kruxsys.klex.playback.FocusChain
import com.kruxsys.klex.playback.ItemTitle
import com.kruxsys.klex.playback.KlexTimeBar
import com.kruxsys.klex.playback.MarkersController
import com.kruxsys.klex.playback.NextEpisodeResolver
import com.kruxsys.klex.playback.NowPlaying
import com.kruxsys.klex.playback.PlaybackController
import com.kruxsys.klex.playback.PlaybackController.SubtitleChoice
import com.kruxsys.klex.playback.PlaybackErrors
import com.kruxsys.klex.playback.PlaybackProblem
import com.kruxsys.klex.playback.PlayerControls
import com.kruxsys.klex.playback.PlayerCover
import com.kruxsys.klex.playback.PlayerOverlays
import com.kruxsys.klex.playback.PlayerTimes
import com.kruxsys.klex.playback.SkipBarOverlay
import com.kruxsys.klex.playback.touch.ControlsAutoHide
import com.kruxsys.klex.playback.touch.PlayerGestures
import com.kruxsys.klex.playback.touch.SeekLabels
import com.kruxsys.klex.playback.touch.TouchSeekOverlay
import com.kruxsys.klex.playback.NightMode
import com.kruxsys.klex.playback.PictureFit
import com.kruxsys.klex.playback.SeekThumbnails
import com.kruxsys.klex.playback.StreamInfo
import com.kruxsys.klex.playback.SubtitleShift
import com.kruxsys.klex.playback.SubtitleStyles
import com.kruxsys.klex.playback.SubtitleSizes
import com.kruxsys.klex.playback.TrackNotes
import com.kruxsys.klex.ui.RoomPanel
import com.kruxsys.klex.ui.RoomSnapshot
import com.kruxsys.klex.ui.common.ErrorText
import com.kruxsys.klex.ui.common.formatClock
import com.kruxsys.klex.ui.common.formatRuntime
import com.kruxsys.klex.sync.ClientSyncController
import com.kruxsys.klex.sync.HostRow
import com.kruxsys.klex.sync.HostSyncController
import com.kruxsys.klex.sync.SyncErrors
import com.kruxsys.klex.sync.SyncMode
import com.kruxsys.klex.sync.SyncProtocol
import com.kruxsys.klex.sync.SyncSession
import com.kruxsys.klex.sync.SyncSocket
import com.kruxsys.klex.sync.str
import com.kruxsys.klex.ui.BrowseHost
import com.kruxsys.klex.ui.ItemActionTarget
import com.kruxsys.klex.ui.NavRail
import com.kruxsys.klex.ui.PageScreen
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.PlaybackAwareScreen
import com.kruxsys.klex.ui.ResizeAwareScreen
import com.kruxsys.klex.ui.RailItem
import com.kruxsys.klex.ui.SyncAwareScreen
import com.kruxsys.klex.ui.ScreenEdge
import com.kruxsys.klex.ui.ServerAwareScreen
import com.kruxsys.klex.ui.SyncStatus
import com.kruxsys.klex.ui.common.OptionsAdapter
import com.kruxsys.klex.ui.common.PeerState
import com.kruxsys.klex.ui.common.append
import com.kruxsys.klex.ui.details.DetailsFragment
import com.kruxsys.klex.ui.home.HomeFragment
import com.kruxsys.klex.ui.library.LibraryFragment
import com.kruxsys.klex.ui.search.SearchFragment
import com.kruxsys.klex.ui.settings.SettingsFragment
import com.kruxsys.klex.ui.downloads.DownloadsFragment
import com.kruxsys.klex.ui.sync.SyncFragment
import com.kruxsys.klex.ui.activity.ActivityFragment
import com.kruxsys.klex.ui.ChecklistRow
import com.kruxsys.klex.ui.seerr.DiscoverFragment
import com.kruxsys.klex.ui.seerr.SeerrDetailsFragment
import com.kruxsys.klex.seerr.SeerrApi
import com.kruxsys.klex.downloads.DownloadController
import com.kruxsys.klex.downloads.DownloadServers
import com.kruxsys.klex.downloads.KlexDownloads
import com.kruxsys.klex.downloads.DownloadStore
import com.kruxsys.klex.downloads.DownloadFormat
import com.kruxsys.klex.downloads.DownloadUrls
import com.kruxsys.klex.downloads.LocalSource
import com.kruxsys.klex.downloads.OfflineProgress
import com.kruxsys.klex.downloads.ProgressSync
import kotlinx.coroutines.delay
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference

/**
 * The TV shell: navigation rail, screens (fragments) in the content area, the right-hand option
 * panel, the player overlay, and remote-key routing. Playback lives in [PlaybackController]; room
 * sync in [SyncSocket], [HostSyncController] and [ClientSyncController].
 */
@UnstableApi
class PlexLibraryActivity : AppCompatActivity(), BrowseHost, SyncSocket.Listener, ClientSyncController.Ui, HoldKeySink {

    companion object {
        private const val TAG = "PlexLibrary"
        /** How long to wait for plex.tv or the server before offering Retry. */
        private const val CONNECT_TIMEOUT_MS = 30_000L
        private const val LEAVE_ROOM_BACK_WINDOW_MS = 2000L
        private const val EXIT_BACK_WINDOW_MS = 2000L

        /** How long a backgrounded phone keeps its sync room before leaving it. */
        private const val ROOM_HOLD_MS = 60_000L
        private const val SKIP_REPEAT_MS = 300L
        private const val BAR_TITLE_FADE_MS = 150L
        /** How often a playing download's resume point is saved. */
        private const val LOCAL_PROGRESS_MS = 10_000L
        /** How long Play on a download waits for its server before playing it offline. */
        private const val OFFLINE_META_TIMEOUT_MS = 4_000L
        /** How long the preview image stays after a skip with the controls hidden (the bar fades at 1.5 s). */
        private const val SKIP_THUMB_MS = 1200L
        /** Playing this long without a picture: there is none to wait for. */
        private const val NO_PICTURE_MS = 2_000L
        /** The host's connection dot on the room timeline line. */

        private const val DEST_SEARCH = "search"
        private const val DEST_HOME = "home"
        private const val DEST_DISCOVER = "discover"
        private const val DEST_SYNC = "sync"
        private const val DEST_DOWNLOADS = "downloads"
        /** Set by AuthActivity when plex.tv couldn't be reached and there are downloads: open on Downloads. */
        const val EXTRA_OFFLINE = "offline"
        private const val DEST_ACTIVITY = "activity"
        private const val DEST_SETTINGS = "settings"
        private const val DEST_LIBRARY_PREFIX = "lib:"
    }

    // ------------------- views -------------------
    private lateinit var root: ViewGroup
    private lateinit var content: ViewGroup
    private lateinit var railView: ViewGroup
    private lateinit var playerView: PlayerView
    private lateinit var playerContainer: ViewGroup
    private lateinit var sidePanel: View
    private lateinit var sidePanelFader: Fader
    private lateinit var roomPanelView: View
    private lateinit var browseColumn: View
    private lateinit var appBar: View
    private lateinit var appBarTitle: TextView
    private lateinit var appBarButton: ImageView
    /** The screen the bar's title belongs to. */
    private var appBarScreen: Fragment? = null
    private lateinit var panelScrim: View
    private lateinit var panelScrimFader: Fader
    private val basePadding = HashMap<View, IntArray>()

    /** How far the status bar reaches down; messages stay below it. */
    private var barsTop = 0
    private var inPip = false

    /**
     * ✅ Backgrounding a phone used to stop playback and leave the room outright - and a host leaving
     * closes the room for everyone in it. Now the room is held for a moment so glancing at another app
     * (or closing a PiP window) doesn't end the watch party; if we really are gone, it leaves cleanly.
     */
    private val releaseRoomRunnable = Runnable {
        if (session.mode != SyncMode.NONE) {
            stopPlaybackBecauseRoomEnded(getString(R.string.room_left_in_background))
            disconnectSync()
        }
    }
    private lateinit var sidePanelTitle: TextView
    private lateinit var sidePanelList: RecyclerView
    private lateinit var panelAdapter: OptionsAdapter
    private lateinit var navRail: NavRail
    private lateinit var overlays: PlayerOverlays
    private lateinit var roomPanel: RoomPanel
    private lateinit var markers: MarkersController

    // ------------------- sources (2.7.0: Plex and/or Jellyfin and/or Emby at once) -------------------
    /**
     * What every screen, the player and the room client call: hands each call to the server it names
     * (Plex, Jellyfin or Emby) and stamps the items with their server ([SourceRouter]).
     */
    private val router = SourceRouter()
    override val api: LibraryApi get() = router

    /** The Plex account's server list, connection race and offline progress; null without a Plex source. */
    private var plexApi: PlexApi? = null

    override val hasPlex: Boolean get() = plexApi != null
    override lateinit var prefs: AppPrefs
        private set

    /** Each signed-in source in the user's order, with its server, libraries and load state. */
    private val states = LinkedHashMap<String, SourceState>()
    override val sourceStates: List<SourceState> get() = states.values.toList()

    /** The Plex account's servers (the picker) — Jellyfin/Emby servers are in [servers] too. */
    private var plexServers: List<PlexServer> = emptyList()

    // ✅ keep the fetched servers so we can find the host's server by serverId (every source's)
    override val servers: List<PlexServer>
        get() = plexServers + states.values.mapNotNull { st -> st.server?.takeIf { !it.isPlex } }

    /** The selected Plex server (as before 2.7.0), once its libraries loaded. */
    private var selectedServer: PlexServer? = null

    /** The Plex server whose sections failed to load, tried again by retryConnection. */
    private var pendingServer: PlexServer? = null

    /** Nothing could be loaded from any source: why (Home shows it with Retry). */
    override var connectionError: String? = null
        private set

    /**
     * The current server for single-server screens: the selected Plex server, else the first source that
     * loaded. Items carry their own server ([PlexItem.serverId], [serverById]).
     */
    override val server: PlexServer?
        get() = selectedServer?.takeIf { states[Source.PLEX_ID]?.ready == true }
            ?: states.values.firstOrNull { it.ready }?.server
    override val isOffline: Boolean get() = server == null && connectionError != null
    override lateinit var downloads: DownloadController
        private set

    /** The current server's libraries. */
    override val sections: List<PlexSection>
        get() = server?.let { srv -> allSections.filter { it.serverId == srv.clientIdentifier } }.orEmpty()

    override val allSections: List<PlexSection>
        get() = states.values.filter { it.ready }.flatMap { it.sections }

    override fun serverById(id: String?): PlexServer? {
        if (id == MergedLibraryApi.SERVER_ID) return MergedLibraryApi.SERVER
        return id?.let { want -> servers.firstOrNull { it.clientIdentifier == want } ?: selectedServer?.takeIf { it.clientIdentifier == want } } ?: server
    }

    /** Merged libraries are on (Settings › Merge libraries) and there is more than one source to merge. */
    private val mergeOn: Boolean get() = states.size > 1 && prefs.mergeLibraries

    /** The merged "Movies" / "TV Shows" libraries ([MergedLibraryApi]), over every loaded source's libraries. */
    private val mergedApi by lazy {
        MergedLibraryApi(
            real = router,
            libraries = { readyLibraries() },
            pick = ::pickCopy,
            onSourceFailed = { names -> runOnUiThread { showMessage("Couldn't reach ${names.joinToString(", ")}: showing the other sources") } }
        )
    }

    /** Every loaded source's (server, library) pairs, in source order (read from any thread). */
    @Volatile private var readyLibrarySnapshot: List<Pair<PlexServer, PlexSection>> = emptyList()
    private fun readyLibraries(): List<Pair<PlexServer, PlexSection>> = readyLibrarySnapshot

    /** Which copy of a title a merged card shows and plays: Settings › Preferred source, else source order. */
    private fun pickCopy(copies: List<PlexItem>): PlexItem =
        CopyChooser.choose(copies, prefs.preferredSources, prefs.sources.map { it.id })

    /** The merged libraries in the menu (merging on), then every source's own. */
    private fun railSections(): List<PlexSection> {
        val own = allSections
        if (!mergeOn) return own
        val merged = listOf("movie", "show").filter { t -> own.any { it.type == t } }.map(MergedLibraryApi::section)
        return merged + own
    }

    // ------------------- playback -------------------
    private lateinit var playback: PlaybackController
    private val player: ExoPlayer get() = playback.player
    /** What the player view is given: skips use the Settings amounts. */
    private val viewPlayer: Player get() = playback.viewPlayer
    private lateinit var skipBar: SkipBarOverlay
    /** The controls' timer and fades; on touch also immersive mode. */
    private lateinit var controls: PlayerControls
    private val isTouch: Boolean by lazy { DeviceProfile.isTouch(this) }
    /** Touch only (null on TV): the video's gestures and what they show. */
    private var playerGestures: PlayerGestures? = null
    private var touchSeekOverlay: TouchSeekOverlay? = null
    /** Settings > Name shown in rooms, else the device model. */
    private val roomDisplayName: String get() = prefs.roomName?.takeIf { it.isNotBlank() } ?: SyncProtocol.defaultName
    private var lastSkipAtUptime = 0L
    private lateinit var nextEpisodes: NextEpisodeResolver
    private val nowPlaying = NowPlaying()
    /** The server the playing item is on: ours when playing locally, the host's when following. */
    private var playingServer: PlexServer? = null

    // ------------------- sync -------------------
    private val session = SyncSession()
    private lateinit var socket: SyncSocket
    private lateinit var hostSync: HostSyncController
    private lateinit var clientSync: ClientSyncController
    private var rooms: List<HostRow> = emptyList()

    /** The server the room we host or joined belongs to (a room is scoped to one server). */
    private var roomServerId: String? = null
    private var lastSyncNotice: String? = null

    // ------------------- navigation / focus -------------------
    private var currentTopId: String? = null
    private var lastContentFocus: WeakReference<View>? = null
    private val detailsFocusStack = ArrayDeque<WeakReference<View>?>()
    private var focusBeforePlayer: WeakReference<View>? = null
    private var panelReturnFocus: WeakReference<View>? = null
    private var panelOnPick: ((Int) -> Unit)? = null

    /** A side panel list. Lists opened by a pick keep their parent, so BACK steps back up instead of closing. */
    private data class PanelPage(val title: String, val options: List<PanelOption>, val onPick: (Int) -> Unit, val focusIndex: Int? = null)
    private var currentPanelPage: PanelPage? = null
    private val panelStack = ArrayDeque<PanelPage>()
    /** Set while a pick runs: the lists above it (last = the one picked from, on that row) and where focus returns on close. */
    private var pendingPanelParent: Pair<List<PanelPage>, WeakReference<View>?>? = null
    private var lastClientBackAtUptime = 0L
    private var lastExitBackAtUptime = 0L

    override val isPlayerVisible: Boolean
        get() = playerContainer.isVisible

    /** The in-app updater (2.6.0): its offers wait while something plays or the device is in a room. */
    override lateinit var updates: UpdateController

    private val isOptionsVisible: Boolean
        get() = sidePanelFader.isShown

    /** Either right-hand panel (options or room) is covering the screen. */
    private val isPanelVisible: Boolean
        get() = isOptionsVisible || roomPanel.isVisible

    override val isRoomClient: Boolean
        get() = session.mode == SyncMode.CLIENT

    private val secrets by lazy { SecretStore(this) }
    override val seerr: SeerrApi by lazy { SeerrApi(prefs, secrets) }
    private val seerrLinker by lazy { SeerrLinker(seerr, prefs) }
    override val tautulli: TautulliClient by lazy { TautulliClient(prefs, secrets) }
    private val tautulliLinker by lazy { TautulliLinker(tautulli, prefs) }

    // =====================================================================================
    // Lifecycle
    // =====================================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_plex_library)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = AppPrefs(this)
        // ✅ No sign-in for the chosen server: back to sign-in (Plex installs from before 2.5.0 read as Plex).
        if (!prefs.hasSignIn()) {
            startActivity(Intent(this, AuthActivity::class.java))
            finish()
            return
        }

        updates = UpdateController(this, prefs, object : UpdateController.Host {
            override val canOfferNow: Boolean
                get() = UpdatePolicy.canOfferNow(
                    playerVisible = ::playerContainer.isInitialized && isPlayerVisible,
                    inRoom = session.mode != SyncMode.NONE,
                    away = isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
                )
            override fun showMessage(text: String) = this@PlexLibraryActivity.showMessage(text)
        })

        bindViews()
        setupWindowInsets()
        placePanels()

        val clientId = PlexClientId.get(this)
        setUpSources(clientId)
        playback = PlaybackController(this, lifecycleScope, clientId, api, prefs) { isPlayerVisible }
        playback.beforeAutomaticRestart = {
            // Like a track change: in a room the reload stays local and isn't sent as a seek/pause.
            if (session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
        }
        playback.onNotice = { showMessage(it) }
        playback.onUnplayable = { showPlaybackProblem(PlaybackErrors.unplayable(it)) }
        playback.onConnectionLost = { showPlaybackProblem(PlaybackErrors.CONNECTION_LOST) }
        playback.onLoading = ::onStreamLoading
        nextEpisodes = NextEpisodeResolver(api, lifecycleScope).apply { onResolved = ::updateTransport }
        downloads = DownloadController(this, lifecycleScope, this, ::playDownload, onQueued = ::followDownloads)
        socket = SyncSocket({ prefs.syncServerUrl }, lifecycleScope, this) {
            // The first frame of every connection: the sign-ins of every source (one source: the same frame
            // as before 2.7.0, byte for byte).
            syncAuthFrame()
        }
        syncUrlInUse = prefs.syncServerUrl
        hostSync = HostSyncController(
            scope = lifecycleScope,
            session = session,
            socket = socket,
            playback = playback,
            nowPlaying = nowPlaying,
            // What the host plays is on the room's server (the copy played): its id and kind go in `state`.
            currentServer = { playingServer ?: serverById(roomServerId) },
            isPlayerVisible = { isPlayerVisible },
            onRemoteStop = { stopPlayerOverlay(sendStop = false) }
        )
        clientSync = ClientSyncController(lifecycleScope, session, socket, playback, nowPlaying, api, this)
        overlays = PlayerOverlays(root) { barsTop + if (isPlayerVisible || !appBar.isVisible) 0 else appBar.height }
        playerCover = PlayerCover(
            root = playerContainer,
            isTouch = isTouch,
            onRetry = ::retryPlayback,
            onSettings = { showTracks() },
            onBack = ::leaveCover
        )
        spinner = DelayedSpinner(findViewById(R.id.playerSpinner))
        skipBar = SkipBarOverlay(findViewById(R.id.skipBar), viewPlayer, onShownChanged = ::placePrompts)
        seekThumbs = SeekThumbnails(this, lifecycleScope)
        seekThumbView = findViewById(R.id.seekThumb)
        seekThumb = Fader(seekThumbView)
        markers = MarkersController(
            scope = lifecycleScope,
            playback = playback,
            nowPlaying = nowPlaying,
            prefs = prefs,
            nextEpisodes = nextEpisodes,
            root = playerContainer,
            ui = object : MarkersController.Ui {
                override val isPlayerVisible get() = this@PlexLibraryActivity.isPlayerVisible
                override val canAdvance get() = session.mode != SyncMode.CLIENT
                override val playbackServer get() = playingServer
                override fun playNext() {
                    playingServer?.let { playNextEpisode(it) }
                }
                override fun showMessage(text: String) = this@PlexLibraryActivity.showMessage(text)
                override fun focusControls() {
                    if (!isPlayerVisible || isPanelVisible || isTouch) return
                    if (controls.isShown) focusPlayerControlsNow() else playerView.requestFocus()
                }
            }
        )
        roomPanel = RoomPanel(findViewById(R.id.roomPanel), object : RoomPanel.Actions {
            override fun startHosting() = this@PlexLibraryActivity.startHosting()
            override fun sendMessage(text: String) = sendRoomMessage(text)
            override fun leave() {
                hideRoomPanel()
                leaveRoom()
            }
            override fun onPanelInputClosed() = Unit
        })

        setupRail()
        setupSidePanel()
        setupBackHandling()
        setupPlayer()

        window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, newFocus ->
            navRail.onFocusMoved(newFocus)
            if (newFocus != null && isDescendant(newFocus, content)) lastContentFocus = WeakReference(newFocus)
        }

        if (hasPlex) startDownloads()
        if (hasPlex && intent.getBooleanExtra(EXTRA_OFFLINE, false) && DownloadStore.hasAny(this)) {
            // plex.tv was out of reach at sign-in: start on the screen that works; servers still load behind it.
            openTop(DEST_DOWNLOADS, DownloadsFragment(), focusContent = false)
        } else {
            openTop(DEST_HOME, HomeFragment(), focusContent = false)
        }
        updateSyncUi()
        loadServers()
    }

    override fun onStart() {
        super.onStart()
        if (!::playback.isInitialized) return

        // We came back inside the grace period: the room is still ours.
        root.removeCallbacks(releaseRoomRunnable)

        if (playerView.player == null) playerView.player = viewPlayer
        updateKeepScreenOn()

        // ✅ onStop cancels the periodic loops; bring back the ones the current state still needs.
        playback.resumeTimelineIfNeeded()
        socket.ensureClockLoop()
        hostSync.resumeLoopsIfNeeded()
        clientSync.resumeLoopsIfNeeded()

        // Paused by leaving: say so, with the controls, instead of a still picture.
        if (isPlayerVisible && !playerCover.isLoading && !playerCover.isShowingProblem && !player.playWhenReady) {
            playerView.post { if (isPlayerVisible) showControls() }
        }

        updates.onStart()
    }

    override fun onResume() {
        super.onResume()
        // Touch: back from another app or the shade, the player is full screen again.
        if (isPlayerVisible && !inPip) controls.enterImmersive()
        // It ended in the small window, or on the way there: now there is a screen to go back to.
        root.post { if (isInFront && isPlayerVisible && player.playbackState == Player.STATE_ENDED) onItemEnded() }
    }

    /** Klex is what the viewer sees, full size: not in a small window, nor on its way there or to the background. */
    private val isInFront: Boolean get() = !inPip && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Touch: a dialog or the system UI took focus and showed the bars; hide them again.
        if (hasFocus && isPlayerVisible && !inPip) controls.enterImmersive()
    }

    /** Any key or touch (buttons included) keeps the controls up for a full timeout from now. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        if (::controls.isInitialized) controls.onUserInteraction()
    }

    override fun onStop() {
        super.onStop()
        if (!::playback.isInitialized) return
        updates.onStop()
        // A downloaded copy keeps where it got to even if the app is never reopened.
        if (isPlayerVisible) saveLocalProgress(final = false)

        // ✅ On touch the room outlives the backgrounding, so pause first: playWhenReady going false
        // sends the pause to the room. Stopping the loops first would leave clients running on a
        // stale state until the grace period expired.
        if (isTouch && session.mode != SyncMode.NONE && !isChangingConfigurations) {
            try { player.pause() } catch (_: Throwable) {}
        }

        // ✅ Cancel anything that could start playback after backgrounding.
        hostSync.pauseLoops()
        clientSync.pauseLoops()
        playback.pauseTimeline()

        // ✅ Leave sync while backgrounded.
        if (!isChangingConfigurations) {
            if (session.mode != SyncMode.NONE) {
                if (isTouch) {
                    // Hold the room; the pause has already gone out (see above).
                    root.postDelayed(releaseRoomRunnable, ROOM_HOLD_MS)
                } else {
                    stopPlaybackBecauseRoomEnded(getString(R.string.room_left_in_background))
                    disconnectSync()
                }
            } else {
                socket.close("background")
            }
        }

        // ✅ Keep the player alive. Just pause + detach from the view.
        try {
            playback.pauseForBackground()
            // Detach view to avoid surface issues on TV backgrounding
            playerView.player = null
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        if (::updates.isInitialized) updates.onDestroy()
        KlexDownloads.peek()?.removeListener(onDownloadsChanged)
        root.removeCallbacks(releaseRoomRunnable)
        if (::playback.isInitialized) {
            overlays.release()
            controls.release()
            markers.stop()
            disconnectSync()
            // Report "stopped" if we're being destroyed mid-playback, so the resume point is saved.
            playback.stopTimeline()
            playerView.player = null
            playback.release()
            socket.release()
        }
        // Closes the preview-thumbnail file (it stayed open until GC).
        if (::seekThumbs.isInitialized) seekThumbs.clear()
        focusHandler.removeCallbacksAndMessages(null)
        if (::seekThumbView.isInitialized) seekThumbView.removeCallbacks(hideSeekThumb)
        super.onDestroy()
    }

    // =====================================================================================
    // Setup
    // =====================================================================================

    private fun bindViews() {
        root = findViewById(R.id.root)
        content = findViewById(R.id.content)
        railView = findViewById(R.id.navRail)
        playerView = findViewById(R.id.playerView)
        playerContainer = findViewById(R.id.playerContainer)
        sidePanel = findViewById(R.id.sidePanel)
        sidePanelFader = Fader(sidePanel)
        roomPanelView = findViewById(R.id.roomPanel)
        browseColumn = findViewById(R.id.browseColumn)
        appBar = findViewById(R.id.appBar)
        appBarTitle = findViewById(R.id.appBarTitle)
        appBarButton = findViewById(R.id.menuButton)
        panelScrim = findViewById(R.id.panelScrim)
        panelScrimFader = Fader(panelScrim)
        setupTouchChrome()
        sidePanelTitle = findViewById(R.id.sidePanelTitle)
        sidePanelList = findViewById(R.id.sidePanelList)
    }

    /**
     * ✅ The app draws edge to edge (forced from Android 15 anyway), so on a phone the status bar sat
     * on top of the first row's title and the gesture bar over the last. The bars are added to the
     * padding each view's layout already declares, on the browse surfaces only: the player keeps the
     * whole screen, because padding it would letterbox the video.
     *
     * A TV reports zero insets, so none of this moves anything there.
     */
    private fun setupWindowInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            // ✅ The window is adjustNothing (below), so the screens make room for the keyboard themselves: it used
            // to cover the field being typed in. A TV's results stay put behind it; only its link form moves.
            val screenIme = if (isTouch || currentScreen() is LinkServiceFragment) ime.bottom else 0
            padForBars(browseColumn, Insets.of(bars.left, bars.top, bars.right, maxOf(bars.bottom, screenIme)))
            padForBars(railView, bars)
            // At the end of the screen: a cutout at the start isn't its concern.
            val panelLeft = if (panelsAtEnd) 0 else bars.left
            padForBars(sidePanel, Insets.of(panelLeft, bars.top, bars.right, bars.bottom), top = panelsAtEnd)

            // ✅ The room panel holds the chat field. The window is adjustNothing so the soft keyboard
            // can never resize the player out from under the video, which means nothing moves the
            // field off the keyboard either - so the panel takes the IME's height as padding itself.
            padForBars(roomPanelView, Insets.of(panelLeft, bars.top, bars.right, maxOf(bars.bottom, ime.bottom)))
            // The player keeps the whole screen, but its chrome must clear the bars.
            // ✅ Touch hides the bars while playing (immersive), so its chrome is padded as if they were
            // there: the controls never sit under a cutout and don't jump when a swipe shows the bars.
            // TV keeps getInsets (it reports none).
            val chrome = if (isTouch) {
                Insets.max(
                    insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars()),
                    insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                )
            } else {
                bars
            }
            barsTop = chrome.top
            playerView.findViewById<View?>(R.id.controller_header)?.let { padForBars(it, chrome, bottom = false) }
            playerView.findViewById<View?>(R.id.controller_panel)?.let { padForBars(it, chrome, top = false) }
            if (isTouch) {
                findViewById<View?>(R.id.skipBar)?.let { padForBars(it, chrome, top = false) }
                findViewById<View?>(R.id.playerPrompts)?.let { padForBars(it, chrome, top = false) }
                findViewById<View?>(R.id.touchScrubBar)?.let { padForBars(it, chrome, top = false) }
                findViewById<View?>(R.id.playerLoadingTop)?.let { padForBars(it, chrome, bottom = false) }
            }
            insets
        }
    }

    /** Layout padding is the baseline; the bars are added to it and re-added on every inset change. */
    private fun padForBars(view: View, bars: Insets, top: Boolean = true, bottom: Boolean = true) {
        val base = basePadding.getOrPut(view) {
            intArrayOf(view.paddingLeft, view.paddingTop, view.paddingRight, view.paddingBottom)
        }
        view.setPadding(
            base[0] + bars.left,
            base[1] + (if (top) bars.top else 0),
            base[2] + bars.right,
            base[3] + (if (bottom) bars.bottom else 0)
        )
    }

    /**
     * The touch-only chrome: an app bar whose button opens the menu, and a backdrop that dismisses the
     * option sheet. ✅ Without a button there was no way in at all on a phone - BACK opened the menu,
     * which left BACK unable to do anything else, so it could never reach Home or exit.
     */
    private fun setupTouchChrome() {
        panelScrim.setOnClickListener {
            when {
                isOptionsVisible -> hidePanel()
                roomPanel.isVisible -> hideRoomPanel()
                else -> panelScrimFader.hide()
            }
        }
        if (DeviceProfile.isTv(this)) return
        appBar.visibility = View.VISIBLE
        appBarButton.setOnClickListener { if (onPushedPage) popDetails() else navRail.focusSelected() }
        supportFragmentManager.addOnBackStackChangedListener { updateAppBar() }

        // ✅ With a bar above the screens, the content must clip. Every browse list sets
        // clipChildren=false so a focused card can zoom past its bounds, which on a TV was harmless
        // (content was the whole screen) - here a scrolled row drew straight over the app bar.
        // Nothing zooms on touch, so clipping costs nothing.
        content.clipChildren = true
    }

    private val onPushedPage: Boolean get() = supportFragmentManager.backStackEntryCount > 0

    /**
     * Touch: the bar above the screens. A top-level screen has the menu button and its name there (its own heading is
     * left out, `page_title_visibility`); a page opened from it has a back arrow and its title ([PageScreen]).
     */
    private fun updateAppBar() {
        if (!isTouch) return
        val pushed = onPushedPage
        val screen = currentScreen()
        appBarButton.setImageResource(if (pushed) R.drawable.ic_arrow_back else R.drawable.ic_menu)
        appBarButton.contentDescription = getString(if (pushed) R.string.app_bar_back else R.string.app_bar_menu)
        val page = screen as? PageScreen
        val title = if (pushed) page?.barTitle else navRail.labelFor(currentTopId)
        val shown = !title.isNullOrEmpty() && (!pushed || page?.showsBarTitle != false)
        appBarTitle.animate().cancel()
        if (!title.isNullOrEmpty()) appBarTitle.text = title
        // Another screen's title is simply replaced; only this page's own fades as its heading scrolls away.
        if (screen === appBarScreen) {
            appBarTitle.animate().alpha(if (shown) 1f else 0f).setDuration(BAR_TITLE_FADE_MS).start()
        } else {
            appBarScreen = screen
            appBarTitle.alpha = if (shown) 1f else 0f
        }
    }

    override fun barChanged() = updateAppBar()

    private fun setupRail() {
        navRail = NavRail(
            rail = railView,
            list = findViewById(R.id.railList),
            serverRow = findViewById(R.id.railServer),
            serverName = findViewById(R.id.railServerName),
            userRow = findViewById(R.id.railUser),
            userName = findViewById(R.id.railUserName),
            onUserClick = ::showUserPicker,
            scrim = findViewById(R.id.railScrim),
            onSelect = ::onRailSelect,
            onServerClick = ::showServerPicker
        )
        navRail.setServerName("Connecting…")
        // Only once a Home user has been picked (an account without other users never shows it); never with
        // Jellyfin (Plex Home users are a Plex feature).
        navRail.setUserName(if (!hasPlex) null else prefs.homeUserTitle)
        rebuildRail()
    }

    private fun rebuildRail() {
        val multi = states.size > 1
        val items = buildList {
            add(RailItem(DEST_SEARCH, R.drawable.ic_search, "Search"))
            add(RailItem(DEST_HOME, R.drawable.ic_home, "Home"))
            add(RailItem(DEST_DISCOVER, R.drawable.ic_discover, "Discover"))
            for (s in railSections()) {
                // Several sources: each library carries its source's tag (PLEX / JF / EMBY); merged ones none.
                val tag = if (multi && s.serverId != MergedLibraryApi.SERVER_ID) states[sourceIdOf(s.serverId)]?.source?.tag else null
                add(RailItem(libraryDest(s), if (s.type == "show") R.drawable.ic_tv else R.drawable.ic_movie, s.title, tag))
            }
            // Downloads and Activity (Tautulli) are Plex features: in the menu only with a Plex source.
            if (hasPlex) add(RailItem(DEST_DOWNLOADS, R.drawable.ic_download, getString(R.string.downloads_title), downloadBadge))
            add(RailItem(DEST_SYNC, R.drawable.ic_sync, "Watch together", syncBadge()))
            if (hasPlex) add(RailItem(DEST_ACTIVITY, R.drawable.ic_activity, "Activity"))
            add(RailItem(DEST_SETTINGS, R.drawable.ic_settings, "Settings"))
        }
        navRail.setItems(items)
        navRail.setSelected(currentTopId)
    }

    /** A library's menu id: its server and key (keys repeat across servers). */
    private fun libraryDest(s: PlexSection) = DEST_LIBRARY_PREFIX + (s.serverId ?: "") + "|" + s.key

    /** The source a server belongs to: a Jellyfin/Emby server's id is its source's; a Plex server's is Plex. */
    private fun sourceIdOf(serverId: String?): String? =
        if (serverId != null && states.containsKey(serverId)) serverId else if (hasPlex) Source.PLEX_ID else null

    private fun setupSidePanel() {
        panelAdapter = OptionsAdapter(emptyList()) { i ->
            val pick = panelOnPick
            // If the pick opens another list straight away, that list steps back to this one (on this row),
            // and on up through every list before it.
            val parent = currentPanelPage?.copy(focusIndex = i)?.let { (panelStack.toList() + it) to panelReturnFocus }
            hidePanel()
            pendingPanelParent = parent
            try {
                pick?.invoke(i)
            } finally {
                pendingPanelParent = null
            }
        }
        sidePanelList.layoutManager = ListLayoutManager(this)
        sidePanelList.adapter = panelAdapter
        sidePanelList.itemAnimator = null
    }

    /** ✅ The only BACK handler: predictive back (targetSdk 36) doesn't deliver KEYCODE_BACK to key listeners. */
    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    roomPanel.closeInputIfOpen() -> Unit
                    // A list opened from another list goes back to it (Audio effects -> Playback settings).
                    isOptionsVisible -> if (panelStack.isNotEmpty()) showPanelPage(panelStack.removeLast()) else hidePanel()
                    roomPanel.isVisible -> hideRoomPanel()
                    isPlayerVisible -> handlePlayerBack()
                    // ✅ Touch: an open drawer closes first. The screen comes after it, or a scrolled
                    // library would take BACK back to its top under the drawer and never let it close.
                    DeviceProfile.isTouch(this@PlexLibraryActivity) && navRail.isOpen -> navRail.close()
                    // The screen first (Details: episode -> season chips -> Play; Library: back to its
                    // top), then close it.
                    (currentScreen() as? BackAwareScreen)?.onBackPressed() == true -> Unit
                    supportFragmentManager.backStackEntryCount > 0 -> popDetails()
                    // ✅ Touch: nothing ever takes focus, so the focus-based rule below can't tell an
                    // open menu from a closed one and BACK kept reopening the menu instead of
                    // dismissing it - it could never be closed. The menu's own state decides here.
                    // ✅ Touch: nothing ever takes focus, so the focus rule below can't tell an open
                    // menu from a closed one. The menu's own state decides, and BACK never opens it -
                    // the app bar button does - so the chain still reaches Home and then exit.
                    DeviceProfile.isTouch(this@PlexLibraryActivity) ->
                        if (navRail.isOpen) navRail.close() else backToHomeOrExit()
                    // From a screen, BACK opens the menu; from the menu it goes Home (closing the menu),
                    // and on Home it asks for a second press to exit.
                    !navRail.contains(currentFocus) -> navRail.focusSelected()
                    else -> backToHomeOrExit()
                }
            }
        })
    }

    /** The tail of the BACK chain: off Home it goes Home, on Home a second press exits. */
    private fun backToHomeOrExit() {
        if (currentTopId != DEST_HOME) {
            openTop(DEST_HOME, HomeFragment(), focusContent = true)
            return
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastExitBackAtUptime < EXIT_BACK_WINDOW_MS) {
            finish()
        } else {
            lastExitBackAtUptime = now
            showMessage("Press BACK again to exit")
        }
    }

    private fun setupPlayer() {
        playerView.player = viewPlayer
        applySubtitleSize()
        NightMode.apply(playerView, prefs.nightDimPercent)
        PictureFit.apply(playerView, prefs.pictureFit)
        // The subtitle size follows the player's height (rotation, PiP, window resizes), and the lift
        // above the controls follows the picture's frame, which changes with every video's shape.
        playerView.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) {
                applySubtitleSize()
                updateSubtitlePosition()
            }
        }
        playerView.subtitleView?.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) updateSubtitlePosition()
        }
        // The transport panel can grow (room peers), so subtitles are re-raised whenever it lays out.
        playerView.findViewById<View?>(R.id.controller_panel)?.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) updateSubtitlePosition()
        }

        playerContainer.setOnClickListener { focusPlayerControlsNow() }
        // Only swallows touches so they never reach the screen behind the player; there's no click to perform.
        @SuppressLint("ClickableViewAccessibility")
        playerContainer.setOnTouchListener { _, _ -> true }
        setupControls()
        if (isTouch) setupTouchPlayer()

        playerView.post {
            wireControllerButtons()
            wireSeekThumbs()
        }

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlayerVisible) playback.reportTimelineNow()
                updateKeepScreenOn()
                if (isPlaying) revealWithoutPicture()
            }

            override fun onRenderedFirstFrame() {
                // While another item is being fetched, this is still the old one's picture.
                if (startJob?.isActive != true) onPictureUp()
            }

            // The stream says now what it plays: Plex may burn in a subtitle that is off, or leave one out.
            override fun onTracksChanged(tracks: Tracks) = updateActionLabel()

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    clientSync.onLocalPlayWhenReadyChanged(playWhenReady)
                }
                updateSpinner()
                refreshPipParams()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (isPlayerVisible) playback.reportTimelineNow()
                updateSpinner()
                refreshPipParams()
                if (playbackState == Player.STATE_ENDED && isPlayerVisible) onItemEnded()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "Playback failed", error)
                if (!isPlayerVisible) return
                val notice = playback.recoverFromError(error)
                if (notice != null) showMessage(notice)
                else showPlaybackProblem(PlaybackErrors.problem(error.errorCode, PlaybackErrors.httpStatus(error), local = playback.isLocal))
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK && clientSync.onLocalSeek() && isPlayerVisible) {
                    playback.reportTimelineNow()
                }
            }
        })

        playerView.post {
            listOf(androidx.media3.ui.R.id.exo_play_pause, androidx.media3.ui.R.id.exo_progress).forEach { id ->
                playerView.findViewById<View?>(id)?.apply {
                    isFocusable = true
                    isFocusableInTouchMode = true
                    isClickable = true
                }
            }
            playerView.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)?.apply {
                setAnimationEnabled(false)
                // Time left and the clock update with the position while the controls are showing.
                setProgressUpdateListener { position, _ -> updateTimeLeft(position) }
            }
            if (isTouch) clearTouchModeFocus()
        }

        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            if (visibility == View.VISIBLE) {
                updateHeader()
                updateTimeLeft(player.currentPosition)
            }
            controls.onControllerVisibility(visibility)
        })

        playerView.controllerAutoShow = false
        playerView.useController = true
        // ✅ Another track or quality restarts the stream: its last picture stays up meanwhile instead of a black screen.
        // A new item is covered (PlayerCover), so its predecessor's picture is never seen.
        playerView.setKeepContentOnPlayerReset(true)
    }

    private fun setupControls() {
        controls = PlayerControls(
            window = window,
            playerView = playerView,
            player = player,
            isTouch = isTouch,
            timeoutMs = { ControlsAutoHide.timeoutMs(isTouch, storedSec = prefs.controlsHideSecOrNull) },
            errorHold = { playerCover.isShowingProblem },
            panelOpen = { isPanelVisible },
            onShownChanged = { updateSubtitlePosition() }
        )
        // ✅ The player is never up when the activity is created; a recreation while it was (a display or
        // theme change) otherwise left the browse screens without status and navigation bars.
        controls.exitImmersive()
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = controls.reevaluate()
            override fun onPlaybackStateChanged(playbackState: Int) = controls.onPlaybackStateChanged(playbackState)
        })
    }

    /**
     * TOUCH ONLY. Gestures on the video (taps toggle the controls; double-tap seeks and swipes scrub through the
     * same player calls as the buttons).
     */
    private fun setupTouchPlayer() {
        // Over the video and the skip bar, under the prompts and the preview image.
        val overlay = TouchSeekOverlay(playerContainer, playerContainer.indexOfChild(findViewById(R.id.skipBar)) + 1)
        touchSeekOverlay = overlay
        val gestures = PlayerGestures(playerView, object : PlayerGestures.Host {
            override val gesturesEnabled: Boolean
                get() = isPlayerVisible && !inPip && !isPanelVisible && player.currentMediaItem != null
            override val controlsVisible: Boolean get() = controls.isShown
            override val positionMs: Long get() = player.currentPosition
            override val durationMs: Long get() = player.duration.takeIf { it > 0L } ?: (nowPlaying.meta?.durationMs ?: 0L)
            override fun toggleControls() {
                skipBar.hideNow()
                controls.toggle()
            }
            override fun restoreControls(visible: Boolean) = controls.restore(visible)

            /** A double-tap (or a chained tap): one skip, what ⏪ / ⏩ do, with the run's total on that side. */
            override fun seekStep(forward: Boolean, count: Int) {
                if (player.currentMediaItem == null) return
                val step = if (forward) prefs.skipForwardSec else prefs.skipBackSec
                overlay.showSeek(forward, SeekLabels.accumulated(count, step, forward))
                if (controls.isShown) {
                    // The time bar is already on screen: just skip, and keep the controls up a while longer.
                    if (forward) viewPlayer.seekForward() else viewPlayer.seekBack()
                    controls.reevaluate(restart = true)
                } else {
                    // Hidden: the progress-only bar, as a remote's LEFT / RIGHT shows on a TV.
                    // The amount stands on the side that was tapped.
                    skipFromRemote(forward, showAmount = false)
                }
            }

            override fun scrubPreview(targetMs: Long, deltaMs: Long) {
                if (!controls.scrubbing) {
                    // ✅ The scrub panel sits where the centre transport is: the controls step aside.
                    if (controls.isShown) controls.hideNow()
                    skipBar.hideNow()
                    controls.scrubbing = true
                }
                overlay.showScrub(targetMs, deltaMs, durationMs, player.bufferedPosition, chapterStarts(durationMs))
                showSeekThumb(overlay.scrubTimeBar, targetMs)
            }

            /** Released: one seek, through the same player call as the time bar (a room client's goes to the host). */
            override fun scrubCommit(targetMs: Long) {
                endScrub()
                if (player.currentMediaItem != null) viewPlayer.seekTo(targetMs)
            }

            override fun scrubCancel() = endScrub()

            private fun endScrub() {
                controls.scrubbing = false
                overlay.hideScrub()
                seekThumbJob?.cancel()
                seekThumbView.removeCallbacks(hideSeekThumb)
                seekThumbView.postDelayed(hideSeekThumb, 300L)
            }
        })
        playerGestures = gestures
        playerView.setOnTouchListener(gestures)
    }

    /**
     * TOUCH ONLY. ✅ Nothing in the player may take focus from a tap: a view focusable in touch mode spends
     * its first tap on taking focus (the PlayerView then toggled only every other tap, ⚙ and Skip Intro
     * needed two taps, and a TV focus ring sat on Play/Pause). Only focusableInTouchMode is cleared:
     * isFocusable stays, so a keyboard or gamepad on a phone still moves through the controls.
     */
    private fun clearTouchModeFocus() {
        val ids = listOf(
            androidx.media3.ui.R.id.exo_progress
        ) + transportButtons
        for (id in ids) playerView.findViewById<View?>(id)?.isFocusableInTouchMode = false
        for (id in listOf(R.id.skipPrompt, R.id.upNextCard)) playerContainer.findViewById<View?>(id)?.isFocusableInTouchMode = false
        playerView.isFocusableInTouchMode = false
        playerContainer.isFocusableInTouchMode = false
        currentFocus?.let { if (isDescendant(it, playerContainer)) it.clearFocus() }
    }

    private val transportButtons = listOf(
        androidx.media3.ui.R.id.exo_rew_with_amount, androidx.media3.ui.R.id.exo_play_pause, androidx.media3.ui.R.id.exo_ffwd_with_amount,
        R.id.player_next, R.id.player_subtitles, R.id.player_audio, R.id.player_tracks, R.id.player_room, R.id.player_stop
    )

    /**
     * Next only when there is an episode to go to and it's this viewer's choice (a room's viewer follows the host),
     * then LEFT / RIGHT over the buttons that are on screen.
     */
    private fun updateTransport() {
        val next = playerView.findViewById<View?>(R.id.player_next) ?: return
        val server = playingServer
        val meta = nowPlaying.meta
        val follows = session.mode == SyncMode.CLIENT
        // A viewer who left the room goes on alone.
        if (!follows && server != null && meta != null) nextEpisodes.prefetch(server, meta)
        val hadFocus = next.hasFocus()
        next.isVisible = !follows && server != null && nextEpisodes.knownNext(nowPlaying.ratingKey) != null
        val buttons = transportButtons.mapNotNull { playerView.findViewById<View?>(it) }.filter { it.isVisible }
        val chain = FocusChain.of(buttons.map { it.id })
        for (button in buttons) {
            val to = chain.getValue(button.id)
            button.nextFocusLeftId = to.left
            button.nextFocusRightId = to.right
        }
        if (hadFocus && !next.isVisible) focusPlayerControlsNow()
        updateActionLabel()
    }

    private fun wireControllerButtons() {
        playerView.findViewById<View?>(R.id.player_next)?.asTvButton {
            val srv = playingServer ?: return@asTvButton
            playNextEpisode(srv)
        }
        playerView.findViewById<View?>(R.id.player_subtitles)?.asTvButton {
            nowPlaying.meta?.let { showSubtitleOptions(it, it.streams.filter { s -> s.streamType == PlexStream.SUBTITLE }) }
        }
        playerView.findViewById<View?>(R.id.player_audio)?.asTvButton {
            nowPlaying.meta?.let { showAudioOptions(it, it.streams.filter { s -> s.streamType == PlexStream.AUDIO }) }
        }
        playerView.findViewById<View?>(R.id.player_tracks)?.asTvButton { showTracks() }
        playerView.findViewById<View?>(R.id.player_room)?.asTvButton { showRoomPanel() }
        playerView.findViewById<View?>(R.id.player_stop)?.asTvButton { stopEverythingFromUi() }
        for (id in transportButtons) playerView.findViewById<View?>(id)?.setOnFocusChangeListener { _, _ -> updateActionLabel() }
    }

    /**
     * Beside the buttons on a TV: what the focused one does, with its state. Also marks Subtitles while they are on.
     * Play and the skips say it themselves.
     */
    private fun updateActionLabel() {
        val meta = nowPlaying.meta
        val subtitle = meta?.streams?.firstOrNull { it.streamType == PlexStream.SUBTITLE && it.id == playback.shownSubtitleId }
        playerView.findViewById<View?>(R.id.player_subtitles)?.isActivated = subtitle != null
        val label = playerView.findViewById<TextView?>(R.id.player_action) ?: return
        val focused = transportButtons.firstOrNull { playerView.findViewById<View?>(it)?.isFocused == true }
        fun withState(name: Int, state: String?) =
            if (state.isNullOrBlank()) getString(name) else getString(R.string.player_action_state, getString(name), state)
        label.text = when (focused) {
            R.id.player_next -> withState(R.string.player_next, nextEpisodes.knownNext(nowPlaying.ratingKey)?.let { ItemTitle.numbers(it.seasonIndex, it.episodeIndex) })
            R.id.player_subtitles -> withState(R.string.player_subtitles, subtitle?.label ?: getString(R.string.player_subtitles_off))
            R.id.player_audio -> withState(R.string.player_audio, playback.playingAudioStream()?.label)
            R.id.player_tracks -> getString(R.string.player_settings)
            R.id.player_room -> withState(R.string.player_room, session.roomKey)
            R.id.player_stop -> getString(R.string.player_stop)
            else -> ""
        }
        // Next stands on the left of the label, the others on its right.
        label.gravity = if (focused == R.id.player_next) Gravity.START else Gravity.END
    }

    private fun updateHeader() {
        val m = nowPlaying.meta
        val title = playerView.findViewById<TextView?>(R.id.player_title) ?: return
        val subtitle = playerView.findViewById<TextView?>(R.id.player_subtitle) ?: return
        val name = m?.let(ItemTitle::of)
        title.text = name?.title.orEmpty()
        subtitle.text = name?.subtitle.orEmpty()
        playerView.findViewById<KlexTimeBar?>(androidx.media3.ui.R.id.exo_progress)?.titleDurationMs = m?.durationMs ?: 0L
        updateTransport()
    }

    /** Where the time bar is being dragged to; the times beside it follow. */
    private var scrubbingToMs: Long? = null

    /**
     * What stands around the time bar, for [positionMs] or the time being scrubbed to. ✅ The elapsed time followed a
     * scrub and the remaining one didn't, so the two no longer added up.
     */
    private fun updateTimeLeft(positionMs: Long) {
        updateRoomTimeline()
        updateStreamInfo()
        val duration = player.duration.takeIf { it > 0 } ?: nowPlaying.meta?.durationMs ?: 0L
        val at = scrubbingToMs ?: positionMs
        val elapsed = playerView.findViewById<TextView?>(androidx.media3.ui.R.id.exo_position) ?: return
        val remaining = playerView.findViewById<TextView?>(R.id.player_time_left) ?: return
        PlayerTimes.set(elapsed, remaining, at, duration)
        val clock = android.text.format.DateFormat.getTimeFormat(this)
        val now = System.currentTimeMillis()
        playerView.findViewById<TextView?>(R.id.player_clock)?.text = clock.format(java.util.Date(now))
        playerView.findViewById<TextView?>(R.id.player_ends_at)?.text =
            if (duration > 0) getString(R.string.player_ends_at, clock.format(java.util.Date(now + (duration - at).coerceAtLeast(0L)))) else ""
    }

    // ------------------- audio & subtitles -------------------

    private fun showTracks() {
        val meta = nowPlaying.meta ?: return
        val audio = meta.streams.filter { it.streamType == PlexStream.AUDIO }
        val subs = meta.streams.filter { it.streamType == PlexStream.SUBTITLE }
        val currentAudio = audio.firstOrNull { it.id == playback.audioStreamId }
        val currentSub = subs.firstOrNull { it.id == playback.shownSubtitleId }
        val rows = buildList<Pair<PanelOption, () -> Unit>> {
            val qualityNote = if (playback.cappedByMobile()) {
                playback.effectiveQuality().label + " · held down on mobile data · " + playback.streamDescription()
            } else {
                Qualities.byId(prefs.qualityId).label + " · " + playback.streamDescription()
            }
            add(PanelOption("Quality", qualityNote) to { showQualityOptions(meta, advanced = false) })
            // Only for an HDR title.
            meta.hdrFormat?.let { format ->
                val state = if (prefs.hdrEnabled) "On · $format" else "Off · played as SDR"
                add(PanelOption("HDR", listOfNotNull(state, "this TV doesn't report HDR".takeUnless { displaySupportsHdr() }).joinToString(" · ")) to { showHdrOptions(meta, format) })
            }
            if (meta.chapters.size > 1) {
                add(PanelOption("Chapters", currentChapter(meta)?.let(::chapterLabel) ?: "${meta.chapters.size} chapters") to { showChapterOptions(meta) })
            }
            // Clients follow the host, so only the host or a solo viewer picks another episode.
            val seasonKey = meta.parentRatingKey
            if (nowPlaying.isEpisode && session.mode != SyncMode.CLIENT && seasonKey != null) {
                val where = listOfNotNull(meta.parentTitle ?: meta.parentIndex?.let { "Season $it" }, meta.index?.let { "episode $it" })
                add(PanelOption("Episodes", where.joinToString(" · ")) to { showEpisodeOptions(seasonKey, meta.grandparentRatingKey) })
            }
            add(PanelOption("Audio", currentAudio?.label ?: audio.firstOrNull()?.label ?: "Default") to { showAudioOptions(meta, audio) })
            add(PanelOption("Subtitles", currentSub?.label ?: "Off") to { showSubtitleOptions(meta, subs) })
            if (playback.canShiftSubtitles) {
                add(PanelOption("Subtitle sync", SubtitleShift.label(playback.subtitleDelayMs) + " · this title") to { showSubtitleSyncOptions() })
            }
            add(PanelOption("Subtitle look", subtitleLookSummary()) to { showSubtitleLook() })
            add(PanelOption("Audio effects", playback.audioEffectsSummary()) to { showAudioEffects() })
            add(PanelOption("Picture", PictureFit.label(prefs.pictureFit)) to { showPictureFitOptions() })
            add(PanelOption("Night mode", NightMode.label(prefs.nightDimPercent) + " · darkens the picture, not subtitles") to { showNightModeOptions() })
        }
        showOptions("Playback settings", rows.map { it.first }) { i -> rows.getOrNull(i)?.second?.invoke() }
    }

    private fun currentChapter(meta: PlexPlaybackMeta): PlexChapter? {
        val pos = player.currentPosition
        return meta.chapters.lastOrNull { it.startMs <= pos }
    }

    private fun chapterLabel(c: PlexChapter): String = c.title ?: "Chapter ${c.index}"

    /** Jump to a chapter; in a room it's a seek like any other. */
    private fun showChapterOptions(meta: PlexPlaybackMeta) {
        val current = currentChapter(meta)
        val options = meta.chapters.map { c -> PanelOption(chapterLabel(c), formatClock(c.startMs), checked = c == current) }
        showOptions("Chapters", options) { i ->
            val c = meta.chapters.getOrNull(i) ?: return@showOptions
            playback.viewPlayer.seekTo(c.startMs)
            showMessage(chapterLabel(c))
        }
    }

    /** The season's episodes (then the other seasons); picking one plays it from where it was left. */
    private fun showEpisodeOptions(seasonKey: String, showKey: String?) {
        val srv = playingServer ?: return
        val parent = takePanelParent()
        val forItem = nowPlaying.ratingKey
        lifecycleScope.launch {
            val episodes = try {
                withContext(Dispatchers.IO) { api.fetchEpisodes(srv.baseUrl, srv.accessToken, seasonKey) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Episodes failed: ${t.message}")
                showMessage("Couldn't load the episodes")
                return@launch
            }
            // ✅ The viewer may have closed the list or the player while this loaded; opening it
            // now would put a player list over the browse screens, and a pick would switch a stopped player.
            if (!stillWanted(forItem)) return@launch
            val playing = nowPlaying.ratingKey
            val options = episodes.map { e ->
                val state = when {
                    e.ratingKey == playing -> "playing"
                    e.progress != null -> "${formatClock(e.viewOffsetMs)} watched"
                    e.isWatched -> "watched"
                    else -> null
                }
                PanelOption(
                    listOfNotNull(e.episodeIndex?.let { "$it." }, e.title).joinToString(" "),
                    listOfNotNull(e.durationMs?.let { formatRuntime(it) }, state).joinToString(" · "),
                    checked = e.ratingKey == playing
                )
            } + listOfNotNull(showKey?.let { PanelOption("Other seasons…") })
            showOptionsLater(parent, "Episodes", options) { i ->
                val e = episodes.getOrNull(i)
                if (e == null) {
                    showKey?.let(::showSeasonOptions)
                    return@showOptionsLater
                }
                if (e.ratingKey == playing) return@showOptionsLater
                switchToItem(srv, e.ratingKey, if (e.progress != null) e.viewOffsetMs else 0L, ItemTitle.of(e, nowPlaying.meta?.grandparentTitle))
            }
        }
    }

    /**
     * A player list that loaded in the background still belongs on screen: same item still playing,
     * and no other panel opened meanwhile (the pick that started the load already closed its own).
     */
    private fun stillWanted(forItem: String?): Boolean =
        isPlayerVisible && nowPlaying.ratingKey == forItem && !isPanelVisible

    private fun showSeasonOptions(showKey: String) {
        val srv = playingServer ?: return
        val parent = takePanelParent()
        val forItem = nowPlaying.ratingKey
        lifecycleScope.launch {
            val seasons = try {
                withContext(Dispatchers.IO) { api.fetchSeasons(srv.baseUrl, srv.accessToken, showKey) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Seasons failed: ${t.message}")
                showMessage("Couldn't load the seasons")
                return@launch
            }
            // ✅ The viewer may have closed the list or the player while this loaded; opening it
            // now would put a player list over the browse screens, and a pick would switch a stopped player.
            if (!stillWanted(forItem)) return@launch
            val current = nowPlaying.meta?.parentRatingKey
            val options = seasons.map { s ->
                PanelOption(
                    if (s.index == 0) "Specials" else s.title,
                    s.leafCount?.let { "$it episode${if (it == 1) "" else "s"}" },
                    checked = s.ratingKey == current
                )
            }
            showOptionsLater(parent, "Seasons", options) { i ->
                seasons.getOrNull(i)?.let { showEpisodeOptions(it.ratingKey, showKey) }
            }
        }
    }

    /** Fit / Zoom / Stretch (remembered); applies at once. */
    private fun showPictureFitOptions() {
        val options = PictureFit.LABELS.mapIndexed { i, label -> PanelOption(label, PictureFit.NOTES[i], checked = i == prefs.pictureFit) }
        showOptions("Picture", options) { i ->
            prefs.pictureFit = i
            PictureFit.apply(playerView, i)
            showMessage("Picture: ${PictureFit.label(i)}")
        }
    }

    /** Night mode darkness (remembered); applies at once, only on this device. */
    private fun showNightModeOptions() {
        val steps = NightMode.STEPS
        val options = steps.map { pct ->
            PanelOption(NightMode.label(pct), if (pct == 0) "The picture as it is" else null, checked = pct == prefs.nightDimPercent)
        }
        showOptions("Night mode", options) { i ->
            prefs.nightDimPercent = steps[i]
            NightMode.apply(playerView, steps[i])
            showMessage("Night mode: ${NightMode.label(steps[i])}")
        }
    }

    /** HDR on or off for HDR titles (remembered); a change restarts the stream like a quality change. */
    private fun showHdrOptions(meta: PlexPlaybackMeta, format: String) {
        val options = listOf(
            PanelOption("On", "$format as in the file · direct play when possible", checked = prefs.hdrEnabled),
            PanelOption("Off", "SDR · Plex converts the picture (uses the server's HDR tone mapping)", checked = !prefs.hdrEnabled)
        )
        showOptions("HDR", options) { i ->
            val on = i == 0
            if (on == prefs.hdrEnabled) return@showOptions
            // Remembered for every HDR title played after this.
            prefs.hdrEnabled = on
            if (playingServer == null || nowPlaying.ratingKey != meta.ratingKey) return@showOptions
            if (session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
            playback.changeHdr()
            showMessage(if (on) "HDR on" else "HDR off: playing as SDR")
        }
    }

    @Suppress("DEPRECATION") // defaultDisplay: fine for reading the HDR capabilities of the one TV screen
    private fun displaySupportsHdr(): Boolean =
        windowManager.defaultDisplay?.hdrCapabilities?.supportedHdrTypes?.isNotEmpty() == true

    // ------------------- subtitle look (the same settings as Settings › Audio & subtitles) -------------------

    private fun subtitleIsBurned() = playback.subtitleChoice is SubtitleChoice.Burn

    private fun subtitleLookSummary(): String = listOfNotNull(
        SubtitleSizes.LABELS[prefs.subtitleSize.coerceIn(0, SubtitleSizes.LABELS.lastIndex)],
        SubtitleStyles.label(prefs.subtitleStyle),
        SubtitleStyles.colorLabel(prefs.subtitleColor).takeIf { prefs.subtitleStyle > 0 }
    ).joinToString(" · ")

    /** Size, style and colour; remembered for everything, and applied at once. */
    private fun showSubtitleLook() {
        // Plex draws a burned-in subtitle into the picture in its own style; only its size can change.
        val styleNote = "Plex burns this subtitle in: no effect".takeIf { subtitleIsBurned() }
        val rows = buildList<Pair<PanelOption, () -> Unit>> {
            add(PanelOption("Size", SubtitleSizes.LABELS[prefs.subtitleSize.coerceIn(0, SubtitleSizes.LABELS.lastIndex)]) to { showSubtitleSizeOptions() })
            add(PanelOption("Style", listOfNotNull(SubtitleStyles.label(prefs.subtitleStyle), styleNote).joinToString(" · ")) to { showSubtitleStyleOptions() })
            if (prefs.subtitleStyle > 0) {
                add(PanelOption("Colour", listOfNotNull(SubtitleStyles.colorLabel(prefs.subtitleColor), styleNote).joinToString(" · ")) to { showSubtitleColorOptions() })
            }
        }
        showOptions("Subtitle look", rows.map { it.first }) { i -> rows.getOrNull(i)?.second?.invoke() }
    }

    private fun showSubtitleSizeOptions() {
        val note = "Plex burns this subtitle in: the stream restarts".takeIf { subtitleIsBurned() }
        val options = SubtitleSizes.LABELS.mapIndexed { i, label -> PanelOption(label, note, checked = i == prefs.subtitleSize) }
        showOptions("Subtitle size", options) { i ->
            if (i == prefs.subtitleSize) return@showOptions
            prefs.subtitleSize = i
            applySubtitleSize()
            // A burned-in size is fixed by the transcode; in a room that reload stays local, like a track change.
            if (subtitleIsBurned() && session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
            playback.changeSubtitleSize()
            showMessage("Subtitle size: ${SubtitleSizes.LABELS[i]}")
        }
    }

    private fun showSubtitleStyleOptions() {
        val options = SubtitleStyles.LABELS.mapIndexed { i, label -> PanelOption(label, SubtitleStyles.NOTES[i], checked = i == prefs.subtitleStyle) }
        showOptions("Subtitle style", options) { i ->
            prefs.subtitleStyle = i
            applySubtitleSize()
            showMessage("Subtitle style: ${SubtitleStyles.label(i)}")
        }
    }

    private fun showSubtitleColorOptions() {
        val options = SubtitleStyles.COLOR_LABELS.mapIndexed { i, label -> PanelOption(label, checked = i == prefs.subtitleColor) }
        showOptions("Subtitle colour", options) { i ->
            prefs.subtitleColor = i
            applySubtitleSize()
            showMessage("Subtitle colour: ${SubtitleStyles.colorLabel(i)}")
        }
    }

    // ------------------- audio effects (on the device, never sent to Plex) -------------------

    private fun showAudioEffects() {
        val passthroughNote = "no effect on passthrough audio".takeIf { prefs.audioPassthrough && !prefs.stereoDownmix }
        val channels = player.audioFormat?.channelCount
        showOptions(
            "Audio effects",
            listOf(
                PanelOption("Audio sync", AudioEffects.delayLabel(playback.audioDelayMs) + " · " + playback.audioDelaySource()),
                PanelOption("Volume boost", listOfNotNull(AudioEffects.volumeLabel(prefs.volumeBoostDb), passthroughNote).joinToString(" · ")),
                PanelOption("Vocal boost", listOfNotNull(AudioEffects.VOCAL_LABELS[prefs.vocalBoost.coerceIn(0, 3)], passthroughNote).joinToString(" · ")),
                PanelOption("Stereo downmix", listOfNotNull(if (prefs.stereoDownmix) "On" else "Off", channels?.let { "audio is $it ch" }).joinToString(" · "))
            )
        ) { i ->
            when (i) {
                0 -> showAudioSyncOptions()
                1 -> showVolumeBoostOptions()
                2 -> showVocalBoostOptions()
                else -> showStereoOptions()
            }
        }
    }

    private fun showAudioSyncOptions() {
        val steps = AudioEffects.DELAY_STEPS_MS
        val current = playback.audioDelayMs
        val options = steps.map { ms ->
            val note = when {
                ms == prefs.defaultAudioDelayMs -> "Default from Settings"
                ms > 0 -> "Sound later"
                ms < 0 -> "Sound earlier"
                else -> "As in the file"
            }
            PanelOption(AudioEffects.delayLabel(ms), note, checked = ms == current)
        }
        showOptions("Audio sync", options) { i ->
            playback.setAudioDelay(steps[i])
            showMessage("Audio sync: ${AudioEffects.delayLabel(steps[i])}")
        }
    }

    private fun showVolumeBoostOptions() {
        val steps = AudioEffects.VOLUME_STEPS_DB
        val options = steps.map { db ->
            PanelOption(AudioEffects.volumeLabel(db), if (db == 0) "Normal level" else "Loud peaks are softened, not clipped", checked = db == prefs.volumeBoostDb)
        }
        showOptions("Volume boost", options) { i ->
            playback.setVolumeBoost(steps[i])
            showMessage("Volume boost: ${AudioEffects.volumeLabel(steps[i])}")
        }
    }

    private fun showVocalBoostOptions() {
        val options = AudioEffects.VOCAL_LABELS.mapIndexed { level, label ->
            PanelOption(label, AudioEffects.VOCAL_NOTES[level], checked = level == prefs.vocalBoost)
        }
        showOptions("Vocal boost", options) { i ->
            playback.setVocalBoost(i)
            showMessage("Vocal boost: ${AudioEffects.VOCAL_LABELS[i]}")
        }
    }

    private fun showStereoOptions() {
        val options = listOf(
            PanelOption("Off", "Keep all the channels", checked = !prefs.stereoDownmix),
            PanelOption("On", "Fold 5.1 / 7.1 down to 2 channels", checked = prefs.stereoDownmix)
        )
        showOptions("Stereo downmix", options) { i ->
            val on = i == 1
            if (on == prefs.stereoDownmix) return@showOptions
            // With passthrough on the stream restarts; in a room that reload stays local, like a track change.
            if (playback.stereoChangeRestartsStream() && session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
            playback.setStereoDownmix(on)
            showMessage(if (on) "Stereo downmix on" else "Stereo downmix off")
        }
    }

    /** Quality tiers (or the full grid), never above the source (webui settings-menu renderQuality). */
    private fun showQualityOptions(meta: PlexPlaybackMeta, advanced: Boolean) {
        val sourceTier = Qualities.sourceTier(meta.sourceWidth, meta.sourceHeight)
        val list = (if (advanced) Qualities.presets else Qualities.tiers)
            .filter { Qualities.fitsSource(it, sourceTier) }
        val currentId = prefs.qualityId
        val source = listOfNotNull(Qualities.resolutionLabel(sourceTier), Qualities.bitrateLabel(meta.sourceBitrateKbps))
            .joinToString(" · ").ifBlank { null }
        val options = list.map { q ->
            val note = if (q.id == Qualities.ORIGINAL) listOfNotNull(source, q.note).joinToString(" · ") else Qualities.noteFor(q, productOf(playingServer ?: server))
            PanelOption(q.label, note, checked = q.id == currentId)
        } + if (advanced) emptyList() else listOf(PanelOption("More qualities…", "Exact resolution and bitrate"))

        showOptions(if (advanced) "More qualities" else "Quality", options) { i ->
            val pick = list.getOrNull(i)
            if (pick == null) {
                showQualityOptions(meta, advanced = true)
                return@showOptions
            }
            if (pick.id == currentId) return@showOptions
            // Remembered for everything played after this, like the web player.
            prefs.qualityId = pick.id
            if (playingServer == null || nowPlaying.ratingKey != meta.ratingKey) return@showOptions
            if (session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
            playback.changeQuality()
            showMessage("Quality: ${pick.label}")
        }
    }

    private fun showAudioOptions(meta: PlexPlaybackMeta, audio: List<PlexStream>) {
        if (audio.isEmpty()) {
            showMessage("No audio tracks reported for this file")
            return
        }
        val currentId = playback.audioStreamId
        showOptions("Audio", audio.map { PanelOption(it.label, TrackNotes.audio(it), checked = it.id == currentId) }) { i ->
            val pick = audio[i]
            if (pick.id == currentId) return@showOptions
            // Remembered, so the next episode starts in this language too.
            prefs.audioLanguage = pick.languageKey
            rememberShowTracks(meta, audio = pick, subtitle = subtitleStream(meta, playback.subtitleChoice.streamId))
            applyTrackChange(meta, audioStreamId = pick.id, choice = playback.subtitleChoice)
        }
    }

    private fun showSubtitleOptions(meta: PlexPlaybackMeta, subs: List<PlexStream>) {
        val currentId = playback.shownSubtitleId
        val options = listOf(PanelOption("Off", checked = currentId == null)) +
                subs.map { s -> PanelOption(s.label, TrackNotes.subtitle(s, instantly = playback.switchesInstantly(s)), checked = s.id == currentId) }

        showOptions("Subtitles", options) { i ->
            val pick = subs.getOrNull(i - 1)
            if (pick?.id == currentId) return@showOptions
            val choice = playback.subtitleChoiceFor(pick) ?: return@showOptions
            // Remembered: off stays off, and a language carries over to the next item.
            prefs.subtitlesOn = pick != null
            if (pick != null) prefs.subtitleLanguage = pick.languageKey
            rememberShowTracks(meta, audio = meta.streams.firstOrNull { it.id == playback.audioStreamId }, subtitle = pick)
            applyTrackChange(meta, audioStreamId = playback.audioStreamId, choice = choice)
        }
    }

    private fun showSubtitleSyncOptions() {
        val current = playback.subtitleDelayMs
        val options = SubtitleShift.STEPS_MS.map { ms ->
            val note = when {
                ms > 0 -> "Subtitles later"
                ms < 0 -> "Subtitles earlier"
                else -> "As in the file"
            }
            PanelOption(SubtitleShift.label(ms), note, checked = ms == current)
        }
        showOptions("Subtitle sync", options) { i ->
            val ms = SubtitleShift.STEPS_MS[i]
            if (ms == current) return@showOptions
            // The reload stays local in a room, like a track change.
            if (session.mode == SyncMode.CLIENT) {
                clientSync.applyingRemoteFor(2500)
                clientSync.prepareForSyncedItem()
            }
            playback.setSubtitleDelay(ms)
            showMessage("Subtitle sync: ${SubtitleShift.label(ms)}")
        }
    }

    private fun subtitleStream(meta: PlexPlaybackMeta, id: String?): PlexStream? =
        id?.let { meta.streams.firstOrNull { s -> s.id == it } }

    /** An episode's picks also become its show's, so the show keeps its own languages. */
    private fun rememberShowTracks(meta: PlexPlaybackMeta, audio: PlexStream?, subtitle: PlexStream?) {
        val show = meta.grandparentRatingKey ?: return
        prefs.setShowTracks(show, ShowTracks(audio?.languageKey, subtitle != null, subtitle?.languageKey))
    }

    /**
     * Reload with the new tracks. The transcode URL names them explicitly; the part selection is also
     * updated on the server (as the web player does), but only as a best effort. In a room this stays
     * local: the reload is guarded so it isn't sent as a seek/pause, and drift correction waits for it.
     */
    /** The part's stream selection is saved by PlaybackController before the new stream starts. */
    private fun applyTrackChange(meta: PlexPlaybackMeta, audioStreamId: String?, choice: SubtitleChoice) {
        if (playingServer == null || nowPlaying.ratingKey != meta.ratingKey) return
        val audioChanged = audioStreamId != playback.audioStreamId

        if (session.mode == SyncMode.CLIENT) {
            clientSync.applyingRemoteFor(2500)
            clientSync.prepareForSyncedItem()
        }
        playback.changeTracks(audioStreamId, choice)
        // ✅ The panel gave the focus back before this pick was applied: the words beside the button still say the old one.
        updateActionLabel()
        showMessage(if (audioChanged) "Switching audio…" else if (choice == SubtitleChoice.Off) "Subtitles off" else "Updating subtitles…")
    }

    // ------------------- room panel -------------------

    private fun showRoomPanel() {
        if (isOptionsVisible) hidePanel()
        if (!roomPanel.isVisible) panelReturnFocus = currentFocus?.let { WeakReference(it) }
        holdControllerOpen(true)
        if (isTouch) showPanelScrim()
        roomPanel.show(roomSnapshot())
        applyFocusBlocking()
    }

    private fun hideRoomPanel() {
        if (!roomPanel.isVisible) return
        panelScrimFader.hide()
        roomPanel.hide()
        applyFocusBlocking()
        holdControllerOpen(false)
        restorePanelFocus()
    }

    private fun refreshRoomPanel() {
        if (::roomPanel.isInitialized && roomPanel.isVisible) roomPanel.render(roomSnapshot())
        updateRoomTimeline()
    }

    /**
     * Settings > Show the room on the timeline: in a room, the other devices as dots over the time bar (host and
     * viewers in different colours) and a line above it with each one's time and how far it is from you. The bar's
     * gaps are the chapters.
     */
    private fun updateRoomTimeline() {
        if (!::playback.isInitialized) return
        val line = playerView.findViewById<TextView?>(R.id.player_room_peers)
        val shown = prefs.showRoomTimeline && session.mode != SyncMode.NONE && isPlayerVisible
        val live = socket.isOpen
        // Without a connection everyone's place is out of date: a viewer saw the host fall behind by a second each second.
        val others = if (shown && live) session.peers.values.filter { it.id != session.selfId } else emptyList()
        playerView.findViewById<KlexTimeBar?>(androidx.media3.ui.R.id.exo_progress)?.let { bar ->
            bar.chapterStartsMs = chapterStarts(player.duration)
            bar.people = others.map { KlexTimeBar.Person(it.posMs, isHost = it.role == "host") }
        }

        if (line == null) return
        // A host always sees its own status first, so it can tell the room is live even with nobody watching. A viewer
        // sees it while the connection is gone.
        val ownStatus = shown && (session.mode == SyncMode.HOST || !live)
        if (others.isEmpty() && !ownStatus) {
            line.visibility = View.GONE
            return
        }
        val me = playback.positionMs
        val text = SpannableStringBuilder()
        if (ownStatus) {
            val dot = if (live) "●" else "○"
            text.append(dot, ForegroundColorSpan(getColor(if (live) R.color.room_live else R.color.room_offline)), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text.append(
                if (live) {
                    " Live · Hosting ${session.roomKey ?: "…"} · You ${formatClock(me)}" +
                            if (others.isEmpty()) " · nobody watching yet" else ""
                } else {
                    " " + (if (socket.isReconnecting) "Reconnecting…" else "Not connected") + " · You ${formatClock(me)}"
                }
            )
            if (others.isNotEmpty()) text.append("\n")
        }
        // One device per line.
        others.joinTo(text, "\n") { p ->
            val who = if (p.role == "host") "${p.name} (host)" else p.name
            val offSec = (p.posMs - me) / 1000L
            val drift = when {
                offSec > 0L -> "  +${offSec}s"
                offSec < 0L -> "  −${-offSec}s"
                else -> ""
            }
            SpannableStringBuilder().append(this, PeerState.of(p)).append(" $who ${formatClock(p.posMs)}$drift")
        }
        line.text = text
        line.visibility = View.VISIBLE
    }

    /** Where each chapter after the first starts (the first is always at the beginning). */
    private fun chapterStarts(durationMs: Long): List<Long> {
        if (!isPlayerVisible || durationMs <= 0L) return emptyList()
        return nowPlaying.meta?.chapters.orEmpty().map { it.startMs }.filter { it in 1L until durationMs }
    }

    private fun roomSnapshot(): RoomSnapshot {
        val reference = when (session.mode) {
            SyncMode.HOST -> playback.positionMs
            SyncMode.CLIENT -> session.peers.values.firstOrNull { it.role == "host" }?.posMs
            SyncMode.NONE -> null
        }
        return RoomSnapshot(
            mode = syncStatus.mode,
            roomKey = session.roomKey,
            statusLine = syncStatusLine(named = false),
            peers = session.peers.values.toList(),
            selfId = session.selfId,
            referencePosMs = reference,
            chat = session.chat.toList(),
            channelName = session.channelName
        )
    }

    // ------------------- what covers the picture: loading and errors -------------------

    private lateinit var playerCover: PlayerCover
    private lateinit var spinner: DelayedSpinner

    /** The current item has shown a picture, so a restart of its stream keeps that one up instead of the loading view. */
    private var pictureShown = false

    /**
     * Playback stopped and it's up to the viewer: say why, with Try again and Back, until something loads or the
     * player closes. ✅ Never leave the remote with nothing to control, and never a black screen without a word.
     */
    private fun showPlaybackProblem(problem: PlaybackProblem) {
        if (!isPlayerVisible) {
            showMessage(problem.title)
            return
        }
        skipBar.hideNow()
        spinner.hideNow()
        touchSeekOverlay?.hideAll()
        seekThumb.hideNow()
        controls.hideNow()
        playerCover.showProblem(problem, overPicture = pictureShown, inRoom = session.mode == SyncMode.CLIENT, takeFocus = !isPanelVisible)
    }

    /** Try again: the item when it couldn't be opened, else its stream. */
    private fun retryPlayback() {
        val start = retryStart
        if (start != null) start() else playback.retry()
    }

    /** A stream is loading: a new item is already covered; another track, quality or a retry goes on over its last picture. */
    private fun onStreamLoading() {
        if (!isPlayerVisible) return
        updateSpinner()
        if (!playerCover.isShowingProblem) return
        if (!pictureShown) {
            nowPlaying.meta?.let { playerCover.showLoading(ItemTitle.of(it), playingServer) }
            return
        }
        playerCover.hide()
        showControls()
    }

    /** The first picture of an item (or its sound, when there is none): the loading view goes, the controls come. */
    private fun onPictureUp() {
        pictureShown = true
        refreshPipParams()
        if (!isPlayerVisible || !playerCover.isLoading) return
        playerCover.lift(after = { if (isPlayerVisible) showControls() })
    }

    /** ✅ Something plays but no picture came: music, or a decoder that never says so. Never hide it behind the loading view. */
    private fun revealWithoutPicture() {
        if (!playerCover.isLoading) return
        playerView.postDelayed({ if (player.isPlaying && startJob?.isActive != true) onPictureUp() }, NO_PICTURE_MS)
    }

    /** The controls, with the focus on Play on a TV. Nothing in a picture-in-picture window. */
    private fun showControls() {
        if (inPip) return
        controls.show()
        if (!isPanelVisible) playerView.post { focusPlayerControlsNow() }
    }

    /** A stall, or a new stream for the item on screen. The loading and error views speak for themselves. */
    private fun updateSpinner() {
        if (!isPlayerVisible || playerCover.isLoading || playerCover.isShowingProblem) {
            spinner.hideNow()
            return
        }
        spinner.set(playback.isAwaitingStream || (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady))
    }

    /** Back on the loading or error view closes the player; a room's viewer leaves the room (its next sync would reopen it). */
    private fun leaveCover() {
        if (session.mode == SyncMode.CLIENT) stopEverythingFromUi() else stopPlayerOverlay(sendStop = true)
    }

    /**
     * A panel opens over the player or closes. ✅ The controls behind it leave the picture (they used to show around
     * and through the panel) but stay up, so the focus has somewhere to return.
     */
    private fun holdControllerOpen(hold: Boolean) {
        if (!isPlayerVisible) return
        controls.behindPanel = hold
        if (hold && !playerCover.isShowingProblem && !playerCover.isLoading) controls.show()
    }

    private fun View.asTvButton(onClick: () -> Unit) {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setOnClickListener { onClick() }
        clickOnDpadCenter()
    }

    // =====================================================================================
    // Servers and libraries
    // =====================================================================================

    // ------------------- sources -------------------

    /** Jellyfin / Emby apis by source id (Plex's is [plexApi]). */
    private val mbApis = HashMap<String, JellyfinApi>()

    /**
     * The Plex api and one Jellyfin/Emby api per signed-in source; every source starts "loading". A
     * Jellyfin/Emby server is known at once (the address the user entered) and registered with the router.
     */
    private fun setUpSources(clientId: String) {
        val client = JellyfinClient.forDevice(this)
        for (src in prefs.sources) {
            val token = prefs.tokenFor(src) ?: continue
            if (src.isPlex) {
                plexApi = PlexApi(token, clientId).also { router.plex = it }
                states[src.id] = SourceState(src)
                continue
            }
            val dialect = src.dialect ?: continue
            val userId = src.userId ?: continue
            val url = src.url ?: continue
            val mb = if (dialect == MbDialect.EMBY) EmbyApi(userId, client) else JellyfinApi(userId, client)
            val server = PlexServer(
                name = src.serverName ?: src.kindLabel,
                clientIdentifier = src.id,
                baseUrl = url,
                candidates = listOf(url),
                accessToken = token,
                kind = src.kind
            )
            router.register(server, mb)
            mbApis[src.id] = mb
            states[src.id] = SourceState(src, server = server)
        }
        router.register(MergedLibraryApi.SERVER, mergedApi)
        publishServers()
    }

    /** Every server signed in, for [ServerDirectory] (cards find their item's server there). */
    private fun publishServers() {
        ServerDirectory.update(servers + listOfNotNull(selectedServer))
        readyLibrarySnapshot = states.values.filter { it.ready }.flatMap { st -> st.sections.map { st.server!! to it } }
    }

    /** The first frame of every sync connection: each source's sign-in ([SyncProtocol.authFor]). */
    private fun syncAuthFrame(): org.json.JSONObject? {
        val deviceId = PlexClientId.get(this)
        val creds = prefs.sources.mapNotNull { src ->
            val token = prefs.tokenFor(src) ?: return@mapNotNull null
            when (src.kind) {
                Backend.PLEX -> SyncProtocol.Cred("plex", token)
                Backend.JELLYFIN -> SyncProtocol.Cred("jellyfin", token, src.url)
                Backend.EMBY -> SyncProtocol.Cred("emby", token, src.url, src.userId, deviceId)
            }
        }
        return SyncProtocol.authFor(creds)
    }

    private fun setState(id: String, change: (SourceState) -> SourceState) {
        val old = states[id] ?: return
        states[id] = change(old)
        publishServers()
    }

    /**
     * Every source loads at once, each within [CONNECT_TIMEOUT_MS]; ✅ one that is down never holds up the
     * others (its error and Retry show on its own). Nothing loading anywhere is the offline state.
     */
    private fun loadServers() {
        if (states.isEmpty()) {
            signOut()
            return
        }
        for (st in states.values) {
            if (st.source.isPlex) loadPlexServers() else loadMediaBrowserSource(st.source.id)
        }
    }

    /** A source finished loading (or failed): the menu, the screens, and "nothing reachable". */
    private fun sourcesChanged() {
        mergedApi.invalidate()
        rebuildRail()
        updateRailServerName()
        val anyReady = states.values.any { it.ready }
        if (anyReady) {
            if (connectionError != null) {
                connectionError = null
                showMessage("Back online")
                (currentScreen() as? ConnectionAwareScreen)?.onConnectionChanged()
            }
        } else if (states.values.none { it.loading }) {
            val errors = states.values.mapNotNull { st -> st.error?.let { if (states.size > 1) "${st.source.label}: $it" else it } }
            failConnection(errors.joinToString("\n").ifEmpty { "Nothing to browse. Check the network, then Retry." })
            return
        }
        (currentScreen() as? SourcesAwareScreen)?.onSourcesChanged()
        (currentScreen() as? ServerAwareScreen)?.onServerChanged()
    }

    private fun updateRailServerName() {
        val plex = states[Source.PLEX_ID]
        val name = when {
            plex != null && plex.loading && selectedServer == null -> "Connecting…"
            plex != null && selectedServer != null -> selectedServer!!.name
            plex != null -> if (plexServers.isEmpty()) "Offline" else "No server"
            else -> states.values.firstOrNull { it.ready }?.source?.label ?: if (states.values.any { it.loading }) "Connecting…" else "Offline"
        }
        navRail.setServerName(name)
    }

    /** Jellyfin / Emby: one server at the address the user entered (http allowed: Secure connections only is Plex's). */
    private fun loadMediaBrowserSource(id: String) {
        val st = states[id] ?: return
        val server = st.server ?: return
        val mb = mbApis[id] ?: return
        setState(id) { it.copy(loading = true, error = null) }
        lifecycleScope.launch {
            try {
                val list = withinOrNull(CONNECT_TIMEOUT_MS) { mb.fetchSections(server.baseUrl, server.accessToken) } ?: throw java.io.IOException("timed out")
                setState(id) { it.copy(sections = list.map { s -> s.copy(serverId = id) }, loading = false, error = null) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.w(TAG, "Couldn't load ${st.source.kindLabel} libraries: ${ErrorText.describe(t)}")
                val auth = (t as? PlexApi.HttpStatusException)?.code == 401
                setState(id) {
                    it.copy(
                        loading = false,
                        error = if (auth) "Your ${st.source.kindLabel} sign-in has ended. Sign out of it in Settings and add it again."
                        else "Couldn't reach ${server.name} at ${server.baseUrl} (${ErrorText.describe(t)})."
                    )
                }
            }
            sourcesChanged()
        }
    }

    private fun loadPlexServers() {
        val plex = plexApi ?: return
        setState(Source.PLEX_ID) { it.copy(loading = true, error = null) }
        lifecycleScope.launch {
            try {
                // ✅ Bounded: offline, Home used to say "Loading Plex servers…" for good.
                val policy = prefs.connectionPolicy()
                connectionPolicyInUse = policy
                val blocked = java.util.Collections.synchronizedList(mutableListOf<String>())
                val found = withinOrNull(CONNECT_TIMEOUT_MS) { plex.fetchServers(policy, blocked) }
                if (found == null) {
                    plexFailed("No Plex server reachable. Check the network, then Retry.")
                    return@launch
                }
                if (found.isEmpty()) {
                    plexFailed(
                        if (blocked.isNotEmpty()) secureOnlyBlockedMessage(blocked)
                        else "No Plex server reachable on this account. Check the server is on, then Retry."
                    )
                    return@launch
                }
                // The server opened last time is left out by Secure connections only: say why another opens.
                if (blocked.isNotEmpty() && found.none { it.clientIdentifier == prefs.lastServerId } && prefs.lastServerId != null) {
                    showMessage(secureOnlyBlockedMessage(blocked))
                }
                plexServers = found
                publishServers()
                DownloadServers.update(found)
                val pick = found.firstOrNull { it.clientIdentifier == prefs.lastServerId } ?: found.first()
                loadSections(pick, openHome = currentTopId == DEST_HOME && states.values.none { it.ready })
                // The menu is hidden, so say once how to reach it. Touch has the app bar button in view.
                if (DeviceProfile.isTv(this@PlexLibraryActivity) && prefs.takeMenuHint()) showMessage("Press LEFT or BACK for the menu")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading servers", t)
                plexFailed("Couldn't reach plex.tv (${ErrorText.describe(t)}). Check the network, then Retry.")
            }
        }
    }

    private fun plexFailed(message: String) {
        setState(Source.PLEX_ID) { it.copy(loading = false, error = message) }
        sourcesChanged()
    }

    /** A Plex server's libraries (racing its connections); it becomes the selected Plex server. */
    private fun loadSections(target: PlexServer, openHome: Boolean) {
        val plex = plexApi ?: return
        setState(Source.PLEX_ID) { it.copy(loading = true, error = null) }
        updateRailServerName()
        lifecycleScope.launch {
            try {
                // ✅ Race every connection at once instead of waiting out each dead one in turn.
                val (updated, list) = withinOrNull(CONNECT_TIMEOUT_MS) { plex.fetchSectionsWithFallback(target) } ?: throw java.io.IOException("timed out")
                selectedServer = updated
                pendingServer = null
                prefs.lastServerId = updated.clientIdentifier
                // Keep the working URL for sync lookups by server id as well.
                plexServers = plexServers.map { if (it.clientIdentifier == updated.clientIdentifier) updated else it }
                router.register(updated, plex)
                setState(Source.PLEX_ID) {
                    it.copy(server = updated, sections = list.map { s -> s.copy(serverId = updated.clientIdentifier) }, loading = false, error = null)
                }
                DownloadServers.update(plexServers)
                flushOfflineProgress()
                if (openHome) openTop(DEST_HOME, HomeFragment(), focusContent = false)
                sourcesChanged()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading sections", t)
                pendingServer = target
                plexFailed("Couldn't reach ${target.name} (${ErrorText.describe(t)}). Retry, or pick another server from the menu.")
            }
        }
    }

    /** The connection settings the server list was loaded with; a change in Settings reconnects. */
    private var connectionPolicyInUse: ConnectionPolicy? = null

    private fun secureOnlyBlockedMessage(names: List<String>): String =
        "${names.joinToString(", ")} only offers unencrypted (http) connections. " +
                "Turn off Settings › Secure connections only to use it, then Retry."

    /**
     * Settings › Plex connection changed: list the servers again under the new settings and reconnect to the
     * current one (the rail and Home follow; a video already playing keeps its address until it ends).
     */
    private fun applyConnectionSettings() {
        if (!hasPlex) return
        val policy = prefs.connectionPolicy()
        if (policy == connectionPolicyInUse) return
        connectionPolicyInUse = policy
        val current = selectedServer
        // An address the new settings rule out (plain http with Secure connections only on) stops being used now.
        if (current != null && PlexConnections.apply(current, policy)?.candidates?.contains(current.baseUrl) != true) {
            selectedServer = null
            setState(Source.PLEX_ID) { it.copy(sections = emptyList()) }
            rebuildRail()
        }
        connectionError = null
        pendingServer = null
        loadPlexServers()
    }

    /** No source to browse: Home shows [message] with Retry; any other screen gets a toast. */
    private fun failConnection(message: String) {
        connectionError = message
        offerDownloadsOffline()
        val screen = currentScreen()
        if (screen is ConnectionAwareScreen) screen.onConnectionChanged() else showMessage(message)
        (screen as? ServerAwareScreen)?.onServerChanged()
        (screen as? SourcesAwareScreen)?.onSourcesChanged()
    }

    /** Retry everything that isn't loaded (Home's Retry when nothing could be reached). */
    override fun retryConnection() {
        connectionError = null
        (currentScreen() as? ConnectionAwareScreen)?.onConnectionChanged()
        for (st in states.values.filter { !it.ready && !it.loading }) retrySource(st.source.id)
    }

    override fun retrySource(id: String) {
        val st = states[id] ?: return
        if (st.loading) return
        if (!st.source.isPlex) {
            loadMediaBrowserSource(id)
            sourcesChanged()
            return
        }
        val target = pendingServer
        if (target != null && plexServers.isNotEmpty()) loadSections(target, openHome = false) else loadPlexServers()
        sourcesChanged()
    }

    private fun showServerPicker() {
        if (plexServers.isEmpty()) {
            // Without Plex the row names the first source; Settings › Sources is where they're managed.
            if (!hasPlex) openSettings()
            return
        }
        showOptions(
            "Plex server",
            plexServers.map { PanelOption(it.name, checked = it.clientIdentifier == selectedServer?.clientIdentifier) }
        ) { i -> switchServer(plexServers[i]) }
    }

    override fun switchServer(server: PlexServer) {
        if (server.clientIdentifier == selectedServer?.clientIdentifier) return
        // A room belongs to one server: leave it if it is on the Plex server being left.
        if (session.mode != SyncMode.NONE && roomServerId == selectedServer?.clientIdentifier) leaveRoom()
        selectedServer?.let { router.unregister(it.clientIdentifier) }
        selectedServer = null
        connectionError = null
        setState(Source.PLEX_ID) { it.copy(server = null, sections = emptyList()) }
        rebuildRail()
        openTop(DEST_HOME, HomeFragment(), focusContent = false)
        loadSections(server, openHome = true)
    }

    override fun showUserPicker() {
        lifecycleScope.launch {
            val users = withContext(Dispatchers.IO) { HomeUserSwitch.users(this@PlexLibraryActivity, prefs) }
            if (users.size < 2) {
                showMessage("This Plex account has no other Home users")
                return@launch
            }
            val options = users.map { u -> PanelOption(u.title, u.badge, checked = HomeUserSwitch.isCurrent(prefs, u)) }
            showOptions("Who's watching?", options) { i ->
                val user = users[i]
                if (HomeUserSwitch.isCurrent(prefs, user)) return@showOptions
                if (user.protected) HomeUserSwitch.askPin(this@PlexLibraryActivity, user) { pin -> switchUser(user, pin) }
                else switchUser(user, null)
            }
        }
    }

    private fun switchUser(user: HomeUser, pin: String?) {
        lifecycleScope.launch {
            val error = HomeUserSwitch.switch(this@PlexLibraryActivity, prefs, user, pin)
            if (error != null) {
                showMessage(error)
                return@launch
            }
            // Everything (servers, tokens, the room) starts again as the new user.
            disconnectSync()
            startActivity(Intent(this@PlexLibraryActivity, PlexLibraryActivity::class.java))
            finish()
        }
    }

    /** Ends a Jellyfin / Emby sign-in on its server (best effort, off the main thread). */
    private fun logOutOnServer(src: Source) {
        val token = prefs.tokenFor(src) ?: return
        val url = src.url ?: return
        val client = JellyfinClient.forDevice(this)
        Thread {
            when (src.kind) {
                Backend.JELLYFIN -> JellyfinAuth.logout(url, client, token)
                Backend.EMBY -> EmbyAuth.logout(url, client, token)
                Backend.PLEX -> Unit
            }
        }.start()
    }

    /** Every source signed out: back to "Add a server". */
    override fun signOut() {
        disconnectSync()
        for (src in prefs.sources) {
            if (src.isPlex) seerr.forgetSession()   // a Plex-signed Seerr session belongs to the account signing out
            else logOutOnServer(src)
            prefs.removeSource(src.id)
        }
        startActivity(Intent(this, AuthActivity::class.java))
        finish()
    }

    /** Settings › Sources › Sign out: that source only; the library restarts on the others. */
    override fun signOutSource(id: String) {
        val src = prefs.sources.firstOrNull { it.id == id } ?: return
        disconnectSync()
        if (src.isPlex) seerr.forgetSession() else logOutOnServer(src)
        prefs.removeSource(id)
        startActivity(Intent(this, if (prefs.hasSignIn()) PlexLibraryActivity::class.java else AuthActivity::class.java))
        finish()
    }

    /** Settings › Sources › Add: that sign-in; on success it restarts the library with the new source. */
    override fun addSource(kind: Backend) {
        startActivity(
            Intent(this, AuthActivity::class.java).putExtra(
                AuthActivity.EXTRA_SIGN_IN,
                when (kind) {
                    Backend.PLEX -> AuthActivity.SIGN_IN_PLEX
                    Backend.JELLYFIN -> AuthActivity.SIGN_IN_JELLYFIN
                    Backend.EMBY -> AuthActivity.SIGN_IN_EMBY
                }
            )
        )
    }

    // =====================================================================================
    // Navigation
    // =====================================================================================

    private fun onRailSelect(item: RailItem) {
        val sameScreen = item.id == currentTopId
        if (sameScreen && supportFragmentManager.backStackEntryCount == 0) {
            focusContentSoon()
            return
        }
        val fragment: Fragment = when {
            item.id == DEST_SEARCH -> SearchFragment()
            item.id == DEST_HOME -> HomeFragment()
            item.id == DEST_DISCOVER -> DiscoverFragment()
            item.id == DEST_SYNC -> SyncFragment()
            item.id == DEST_DOWNLOADS -> DownloadsFragment()
            item.id == DEST_ACTIVITY -> ActivityFragment()
            item.id == DEST_SETTINGS -> SettingsFragment()
            item.id.startsWith(DEST_LIBRARY_PREFIX) -> {
                val s = railSections().firstOrNull { libraryDest(it) == item.id } ?: return
                LibraryFragment.newInstance(s.key, s.title, s.type, s.serverId)
            }
            else -> return
        }
        openTop(item.id, fragment, focusContent = true)
    }

    private fun openTop(id: String, fragment: Fragment, focusContent: Boolean) {
        val fm = supportFragmentManager
        if (fm.backStackEntryCount > 0) fm.popBackStackImmediate(null, FragmentManager.POP_BACK_STACK_INCLUSIVE)
        detailsFocusStack.clear()
        fm.beginTransaction().replace(R.id.content, fragment, id).commitNow()
        fadeIn(fragment.view)
        currentTopId = id
        lastContentFocus = null
        navRail.setSelected(id)
        updateAppBar()

        if (focusContent) focusContentSoon()
    }

    override fun openLibrary(section: PlexSection) {
        val s = if (section.serverId != null) section else section.copy(serverId = server?.clientIdentifier)
        openTop(libraryDest(s), LibraryFragment.newInstance(s.key, s.title, s.type, s.serverId), focusContent = true)
    }

    override fun openDetails(item: PlexItem) = pushDetails(DetailsFragment.forItem(item))

    override fun openSeerrDetails(mediaType: String, tmdbId: Int) = pushDetails(SeerrDetailsFragment.newInstance(mediaType, tmdbId))

    override fun openPersonSearch(name: String, actorId: String?, serverId: String?) = pushDetails(SearchFragment.forPerson(name, actorId, serverId))

    override fun openLink(service: LinkService) = pushDetails(LinkServiceFragment.newInstance(service))

    override fun openDownloads() {
        openTop(DEST_DOWNLOADS, DownloadsFragment(), focusContent = true)
    }

    // ------------------- downloads: rail badge, offline start -------------------

    /** The rail's Downloads badge: how many are downloading or queued (none when idle). */
    private var downloadBadge: String? = null

    private val onDownloadsChanged: () -> Unit = {
        val active = KlexDownloads.peek()?.entries()?.count { it.status.isActive } ?: 0
        val badge = active.takeIf { it > 0 }?.toString()
        if (badge != downloadBadge) {
            downloadBadge = badge
            rebuildRail()
        }
    }

    /** Engine up when this device has downloads: unfinished ones carry on, and the rail shows activity. */
    private fun startDownloads() {
        if (!DownloadStore.hasAny(this)) return
        followDownloads()
        KlexDownloads.get(this).resumePending()
    }

    /** The rail's badge follows the downloads (a second call changes nothing). */
    private fun followDownloads() {
        KlexDownloads.get(this).addListener(onDownloadsChanged)
        onDownloadsChanged()
    }

    /** Offline with downloads and still on Home: Downloads is the screen that works. */
    private fun offerDownloadsOffline() {
        if (!DownloadStore.hasAny(this)) return
        if (currentTopId != DEST_HOME || supportFragmentManager.backStackEntryCount > 0 || isPlayerVisible) return
        val railHasFocus = currentFocus?.let { isDescendant(it, railView) } == true
        openTop(DEST_DOWNLOADS, DownloadsFragment(), focusContent = !railHasFocus)
    }

    override fun openSettings() {
        openTop(DEST_SETTINGS, SettingsFragment(), focusContent = true)
    }

    override fun linker(service: LinkService): Linker = when (service) {
        LinkService.SEERR -> seerrLinker
        LinkService.TAUTULLI -> tautulliLinker
        // Sign-in from a phone lives in AuthActivity; these are never opened as a linked service.
        LinkService.JELLYFIN_SIGN_IN, LinkService.EMBY_SIGN_IN -> error("not a linked service: $service")
    }

    /**
     * The one way screens change: the new one fades in. A view animation, which leaves the view itself visible and
     * focusable from the start; none with Android's "remove animations".
     */
    private fun screenAnim(): Int = if (ValueAnimator.areAnimatorsEnabled()) R.anim.screen_in else 0

    private fun fadeIn(screen: View?) {
        val anim = screenAnim()
        if (screen != null && anim != 0) screen.startAnimation(AnimationUtils.loadAnimation(this, anim))
    }

    /** A details screen over the current one (hidden, not removed), on the back stack; BACK returns focus where it was. */
    private fun pushDetails(fragment: Fragment) {
        val fm = supportFragmentManager
        detailsFocusStack.addLast(currentFocus?.let { WeakReference(it) })
        val current = fm.findFragmentById(R.id.content)
        fm.beginTransaction()
            .setCustomAnimations(screenAnim(), 0)
            .apply { if (current != null) hide(current) }
            .add(R.id.content, fragment)
            .addToBackStack("details")
            .commit()
    }

    private fun popDetails() {
        val fm = supportFragmentManager
        val back = detailsFocusStack.removeLastOrNull()?.get()
        // ✅ Put focus back on the card first, then remove Details. Removing the focused Details view made
        // Android focus the first focusable view on screen, which scrolled the screen underneath to the top
        // of its section (recycling the card) before focus could be restored.
        val top = fm.findFragmentById(R.id.content)
        val under = fm.fragments.lastOrNull { it !== top && it.id == R.id.content && it.isHidden }
        under?.view?.visibility = View.VISIBLE
        fadeIn(under?.view)
        if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) {
            fm.popBackStackImmediate()
            refreshIfStale(under)
            return
        }
        fm.popBackStack()
        content.post {
            refreshIfStale(under)
            if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) return@post
            focusContentSoon()
        }
    }

    /** Move focus into the current screen once it has something focusable (its data may still be loading). */
    private val focusHandler = Handler(Looper.getMainLooper())

    private fun focusContentSoon(attempt: Int = 0) {
        // Touch has no focus to restore, and nothing in the content is focusable in touch mode.
        if (isTouch) return
        // Its own handler, so onDestroy can drop the retries still pending.
        focusHandler.postDelayed({
            if (isFinishing || isDestroyed || isPlayerVisible || isPanelVisible) return@postDelayed
            val focus = currentFocus
            if (focus != null && isDescendant(focus, content)) return@postDelayed
            if (!content.requestFocus() && attempt < 15) focusContentSoon(attempt + 1)
        }, if (attempt == 0) 0L else 120L)
    }

    private fun currentScreen(): Fragment? = supportFragmentManager.findFragmentById(R.id.content)

    // =====================================================================================
    // Picture in picture (touch only; a TV has nowhere to put it)
    // =====================================================================================

    /** The home gesture with the player up shrinks to PiP rather than tearing the stream down. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        enterPipIfPlaying()
    }

    /**
     * Something plays, or is about to go on after a skip or a stall. ✅ Never without a player: the setting stayed on
     * after it closed, and leaving Klex put the browse screen in a small window.
     */
    private val mayEnterPip: Boolean
        get() = ::playback.isInitialized && isPlayerVisible && pictureShown && !playerCover.isShowingProblem &&
            player.playWhenReady && (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)

    private fun enterPipIfPlaying() {
        if (DeviceProfile.isTv(this) || inPip) return
        if (!mayEnterPip) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try {
            enterPictureInPictureMode(pipParams())
        } catch (t: Throwable) {
            Log.w(TAG, "PiP refused", t)
        }
    }

    /**
     * ✅ Android rejects aspect ratios outside roughly 1:2.39..2.39:1, and throws rather than clamping,
     * so anything odd (or an unknown video size) falls back to 16:9.
     */
    private fun pipParams(): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        val size = player.videoSize
        val ratio = if (size.width > 0 && size.height > 0) {
            val r = size.width.toFloat() / size.height.toFloat()
            if (r in 0.42f..2.39f) Rational(size.width, size.height) else Rational(16, 9)
        } else {
            Rational(16, 9)
        }
        builder.setAspectRatio(ratio)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) builder.setAutoEnterEnabled(mayEnterPip)
        return builder.build()
    }

    /** Keep the params current so the system animates into the right shape. */
    private fun refreshPipParams() {
        if (DeviceProfile.isTv(this)) return
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try {
            setPictureInPictureParams(pipParams())
        } catch (_: Throwable) {}
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        playerCover.small = isInPictureInPictureMode
        // Nothing but the video in a PiP window: no controls, no panels, no message toasts.
        playerView.useController = !isInPictureInPictureMode
        markers.promptsHidden = isInPictureInPictureMode
        if (isInPictureInPictureMode) {
            controls.hideNow()
            if (isOptionsVisible) hidePanel()
            if (roomPanel.isVisible) hideRoomPanel()
            navRail.close()
        }
    }

    /**
     * ✅ A rotation or a resize doesn't recreate this activity (orientation and screenSize are in
     * configChanges, so the player and the sync socket survive), which also means nothing re-inflates
     * and the one-shot doOnLayout that sized each grid never runs again. Tell the screens to re-lay.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        supportFragmentManager.fragments.forEach { (it as? ResizeAwareScreen)?.onScreenResized() }
        placePanels()
    }

    // =====================================================================================
    // Side panel
    // =====================================================================================

    /**
     * For a list that loads before it opens: takes the "opened by a pick" parent now (it only lasts
     * during the pick), and [showOptionsLater] opens the list with it, so BACK still returns there.
     */
    private fun takePanelParent() = pendingPanelParent.also { pendingPanelParent = null }

    private fun showOptionsLater(
        parent: Pair<List<PanelPage>, WeakReference<View>?>?,
        title: String,
        options: List<PanelOption>,
        onPick: (Int) -> Unit
    ) {
        pendingPanelParent = parent
        try {
            showOptions(title, options, onPick)
        } finally {
            pendingPanelParent = null
        }
    }

    override fun showOptions(title: String, options: List<PanelOption>, onPick: (Int) -> Unit) {
        val parent = pendingPanelParent
        pendingPanelParent = null
        if (parent != null) {
            // Opened by a pick: remember the lists it came from, and keep their return focus for the final close.
            panelStack.clear()
            panelStack.addAll(parent.first)
            if (roomPanel.isVisible) roomPanel.hide()
            panelReturnFocus = parent.second
        } else if (!isOptionsVisible) {
            panelStack.clear()
        }
        showPanelPage(PanelPage(title, options, onPick))
    }

    override fun showChecklist(
        title: String,
        rows: List<ChecklistRow>,
        selected: Set<Int>,
        action: (Set<Int>) -> String,
        onDone: (Set<Int>) -> Unit
    ) = showChecklistPage(title, rows, selected, action, onDone, focusIndex = 0, toggled = false)

    /**
     * One state of a checklist. ✅ A tick re-shows the list in place, on the row just picked: the pick
     * made the old state a parent page, so it's dropped from the stack, or BACK would step back through
     * every tick instead of leaving the list.
     */
    private fun showChecklistPage(
        title: String,
        rows: List<ChecklistRow>,
        selected: Set<Int>,
        action: (Set<Int>) -> String,
        onDone: (Set<Int>) -> Unit,
        focusIndex: Int,
        toggled: Boolean
    ) {
        val enabled = rows.indices.filter { rows[it].enabled }.toSet()
        val withAll = enabled.size > 1
        val offset = if (withAll) 2 else 1
        val options = buildList {
            add(PanelOption(action(selected), if (selected.isEmpty()) "Tick at least one below" else null))
            if (withAll) add(PanelOption("All", checked = selected.containsAll(enabled)))
            rows.forEachIndexed { i, r -> add(PanelOption(r.label, r.sub, checked = i in selected)) }
        }
        fun reshow(newSelected: Set<Int>, at: Int) =
            showChecklistPage(title, rows, newSelected, action, onDone, at, toggled = true)

        val parent = takePanelParent()
        if (parent != null) {
            panelStack.clear()
            panelStack.addAll(if (toggled) parent.first.dropLast(1) else parent.first)
            if (roomPanel.isVisible) roomPanel.hide()
            panelReturnFocus = parent.second
        } else if (!isOptionsVisible) {
            panelStack.clear()
        }
        showPanelPage(PanelPage(title, options, { i ->
            when {
                i == 0 -> if (selected.isEmpty()) reshow(selected, 0) else onDone(selected)
                withAll && i == 1 -> reshow(if (selected.containsAll(enabled)) emptySet() else enabled, 1)
                else -> {
                    val r = i - offset
                    val next = when {
                        r !in enabled -> selected
                        r in selected -> selected - r
                        else -> selected + r
                    }
                    reshow(next, i)
                }
            }
        }, focusIndex))
    }

    /** The panels stand at the end of the screen, beside the picture; on a phone held upright there is no beside. */
    private val panelsAtEnd: Boolean
        get() = !DeviceProfile.isPhone(this) || resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    /**
     * ✅ PHONE ONLY, on every rotation. The player is always on its side there, and a sheet as wide as the screen
     * covered the whole picture to show a short list in one corner.
     */
    private fun placePanels() {
        if (!DeviceProfile.isPhone(this)) return
        val atEnd = panelsAtEnd
        val width = if (atEnd) resources.getDimensionPixelSize(R.dimen.side_panel_width) else ViewGroup.LayoutParams.MATCH_PARENT
        sidePanel.updateLayoutParams<FrameLayout.LayoutParams> {
            this.width = width
            height = if (atEnd) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            gravity = if (atEnd) Gravity.END else Gravity.BOTTOM
            // A long list leaves some of the screen to tap beside it, and stays off the status bar.
            topMargin = if (atEnd) 0 else resources.getDimensionPixelSize(R.dimen.sheet_top_margin)
        }
        sidePanel.setBackgroundResource(if (atEnd) R.drawable.side_panel_bg else R.drawable.sheet_bg)
        findViewById<View?>(R.id.sidePanelHandle)?.isVisible = !atEnd
        roomPanelView.updateLayoutParams<FrameLayout.LayoutParams> { this.width = width }
        ViewCompat.requestApplyInsets(root)
    }

    /** Behind a panel on touch, where a tap closes it: light over the player, so a picked subtitle or picture shows. */
    private fun showPanelScrim() {
        panelScrim.setBackgroundResource(if (isPlayerVisible) R.color.player_dim else R.color.scrim)
        panelScrimFader.show()
    }

    private fun showPanelPage(page: PanelPage) {
        if (roomPanel.isVisible) {
            roomPanel.hide()
        } else if (!isOptionsVisible && panelReturnFocus == null) {
            panelReturnFocus = currentFocus?.let { WeakReference(it) }
        }
        holdControllerOpen(true)
        currentPanelPage = page
        panelOnPick = page.onPick
        if (isTouch) showPanelScrim()
        sidePanelTitle.text = page.title
        panelAdapter.submit(page.options)
        sidePanelFader.show()
        sidePanel.bringToFront()
        applyFocusBlocking()

        val initial = (page.focusIndex ?: page.options.indexOfFirst { it.checked }).coerceIn(0, (page.options.size - 1).coerceAtLeast(0))
        sidePanelList.scrollToPosition(initial)
        sidePanelList.post {
            (sidePanelList.findViewHolderForAdapterPosition(initial)?.itemView ?: sidePanelList).requestFocus()
        }
    }

    private fun hidePanel() {
        sidePanelFader.hide()
        panelScrimFader.hide()
        panelOnPick = null
        currentPanelPage = null
        panelStack.clear()
        applyFocusBlocking()
        holdControllerOpen(false)
        restorePanelFocus()
    }

    private fun restorePanelFocus() {
        val back = panelReturnFocus?.get()
        panelReturnFocus = null
        // The view that opened the panel may be gone (e.g. the menu closed behind it).
        if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) return
        if (isPlayerVisible) focusPlayerControlsNow() else focusContentSoon()
    }

    /** Keep the remote out of whatever is covered: screens under the player, everything under the panel. */
    private fun applyFocusBlocking() {
        val blockBrowse = isPlayerVisible || isPanelVisible
        content.descendantFocusability = if (blockBrowse) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        railView.descendantFocusability = if (blockBrowse || !navRail.acceptsFocus) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
        playerContainer.descendantFocusability = if (isPanelVisible) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_BEFORE_DESCENDANTS
    }

    override fun showMessage(text: String) = overlays.showMessage(text)

    private var swallowingCenter = false

    /** What had the focus when OK went down, until it is released. */
    private var centerPressedOn: View? = null

    override fun swallowCenterUntilUp() {
        swallowingCenter = true
    }

    override fun showItemActions(target: ItemActionTarget) {
        val srv = serverById(target.serverId) ?: return
        val group = target.type == "show" || target.type == "season"
        val actions = buildList {
            if (!target.watched) add(PanelOption(if (group) "Mark all watched" else "Mark watched") to true)
            if (target.watched || target.partlyWatched) {
                val note = if (group) null else "Clears where you stopped".takeIf { target.partlyWatched && !target.watched }
                add(PanelOption(if (group) "Mark all unwatched" else "Mark unwatched", note) to false)
            }
        }
        // A movie or an episode can also be downloaded (or, once it is, offers its download's actions).
        // Downloads are for Plex servers only.
        val canDownload = srv.isPlex && (target.type == "movie" || target.type == "episode")
        val downloadStatus = if (canDownload) KlexDownloads.peek()?.statusOf(srv.clientIdentifier, target.ratingKey) else null
        val downloadRow = if (canDownload) PanelOption(
            if (downloadStatus == null) getString(R.string.details_download) else "Download: " + DownloadFormat.buttonLabel(downloadStatus),
            "Watch it without a network".takeIf { downloadStatus == null }
        ) else null
        showOptions(target.title, actions.map { it.first } + listOfNotNull(downloadRow)) { i ->
            if (downloadRow != null && i == actions.size) {
                downloads.downloadOrShow(srv, target.ratingKey)
                return@showOptions
            }
            val watched = actions.getOrNull(i)?.second ?: return@showOptions
            lifecycleScope.launch {
                // A merged title: every copy (each on its own server), in parallel; failures are named.
                val failed = markEveryCopy(srv, target.ratingKey, target.copies, watched)
                if (failed.size == 1 + target.copies.size) {
                    showMessage("Couldn't reach the server")
                    return@launch
                }
                if (failed.isNotEmpty()) showMessage("Couldn't mark it on ${failed.joinToString(", ")}")
                showMessage("${target.title}: ${if (watched) "watched" else "unwatched"}")
                // The same refresh as after playing: progress bars, badges, Continue Watching.
                notifyPlaybackChanged(target.ratingKey.takeIf { target.type == "episode" })
            }
        }
    }

    /**
     * Mark watched / unwatched on [server]'s [ratingKey] and on every other copy, in parallel. The names of
     * the servers that failed (empty: all done).
     */
    private suspend fun markEveryCopy(server: PlexServer, ratingKey: String, copies: List<PlexItem>, watched: Boolean): List<String> =
        withContext(Dispatchers.IO) {
            val targets = listOf(server to ratingKey) + copies.mapNotNull { c -> serverById(c.serverId)?.takeIf { c.serverId != null }?.let { it to c.ratingKey } }
            targets.distinctBy { it.first.clientIdentifier + "|" + it.second }.map { (srv, key) ->
                async {
                    runCatching { api.setWatched(srv.baseUrl, srv.accessToken, key, watched) }
                        .onFailure { Log.w(TAG, "Marking $key on ${srv.name} failed: ${it.message}") }
                        .exceptionOrNull()?.let { srv.name }
                }
            }.awaitAll().filterNotNull()
        }

    /** The merge setting or the preferred source changed: the menu, and the merged lists picked again. */
    private var mergeInUse: Pair<Boolean, List<String>>? = null

    private fun applyMergeSettings() {
        val now = mergeOn to prefs.preferredSources
        if (now == mergeInUse) return
        val first = mergeInUse == null
        mergeInUse = now
        if (first) return
        mergedApi.invalidate()
        rebuildRail()
        // A merged library left open after merging was turned off: Home.
        if (!mergeOn && currentTopId?.contains(MergedLibraryApi.SERVER_ID) == true) openTop(DEST_HOME, HomeFragment(), focusContent = false)
        (currentScreen() as? SourcesAwareScreen)?.onSourcesChanged()
    }

    /** "Plex" / "Jellyfin" / "Emby" for [srv]'s kind. */
    private fun productOf(srv: PlexServer?): String? = when (srv?.kind) {
        Backend.PLEX -> "Plex"
        Backend.JELLYFIN -> "Jellyfin"
        Backend.EMBY -> "Emby"
        null -> null
    }

    // ------------------- settings -------------------

    override fun settingsChanged() {
        KlexDownloads.peek()?.applySettings()
        playback.reloadPrefs()
        updateRoomTimeline()
        applySubtitleSize()
        NightMode.apply(playerView, prefs.nightDimPercent)
        PictureFit.apply(playerView, prefs.pictureFit)
        controls.reevaluate(restart = true)
        updateKeepScreenOn()
        applyConnectionSettings()
        applyMergeSettings()
        // A different sync server: leave the old one (a room lives on its server).
        if (prefs.syncServerUrl != syncUrlInUse) {
            syncUrlInUse = prefs.syncServerUrl
            disconnectSync()
            syncAuthError = null
            rooms = emptyList()
            rooms = emptyList()
            updateSyncUi()
        }
    }

    /** Why the room list is empty while browsing (Plex sign-in refused, server unreachable), or null. */
    private var syncAuthError: String? = null

    /** The sync server the socket was set up for; a change in Settings disconnects. */
    private var syncUrlInUse: String? = null

    /**
     * Subtitles the player draws (sidecar and embedded text); burned-in ones get the size from the transcode.
     * ✅ A fixed size from the player's height, the same for every video: the SubtitleView lives inside
     * the video's aspect-ratio frame, so the old fractional size shrank on wide films and grew with
     * Zoom/Fill. Font sizes set inside the file (SSA/ASS, TTML, WebVTT) are ignored for the same reason.
     */
    private fun applySubtitleSize() {
        val view = playerView.subtitleView ?: return
        val height = playerView.height
        if (height > 0) {
            view.setFixedTextSize(TypedValue.COMPLEX_UNIT_PX, SubtitleSizes.textSizePx(prefs.subtitleSize, height))
        } else {
            // Not laid out yet: the layout listener in setupPlayer applies it once it has a height.
            view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * SubtitleSizes.textScale(prefs.subtitleSize))
        }
        view.setApplyEmbeddedFontSizes(false)
        SubtitleStyles.apply(view, prefs.subtitleStyle, prefs.subtitleColor)
    }

    /** Subtitles sit just above the transport panel while the controls are up, and back down after. */
    private fun updateSubtitlePosition() {
        val view = playerView.subtitleView ?: return
        val panel = playerView.findViewById<View?>(R.id.controller_panel)
        val height = view.height.takeIf { it > 0 } ?: playerView.height
        val fraction = if (controls.isShown && !controls.behindPanel && panel != null && panel.height > 0 && height > 0) {
            // ✅ The padding is a fraction of the SubtitleView, which is only as tall as the picture.
            // Measuring against the whole player left subtitles behind the controls on wide films;
            // the part of the player below the picture (black bar) already counts towards clearing them.
            val below = (playerView.height - bottomInPlayer(view)).coerceAtLeast(0)
            ((panel.height - below).toFloat() / height + 0.02f).coerceIn(SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION, 0.6f)
        } else {
            SubtitleView.DEFAULT_BOTTOM_PADDING_FRACTION
        }
        view.setBottomPaddingFraction(fraction)
        placePrompts()
    }

    /** Skip Intro and Up Next stand in the corner, or over the time bar while there is one (controls or skip bar). */
    private fun placePrompts() {
        if (!::markers.isInitialized) return
        val up = controls.isShown && !controls.behindPanel
        val panel = playerView.findViewById<View?>(R.id.controller_panel)
        val prompts = playerContainer.findViewById<View?>(R.id.playerPrompts)
        val covered = when {
            up && panel != null -> panel.height - panel.paddingTop
            !up && skipBar.isShown -> skipBar.rowHeight
            else -> 0
        }
        val raise = if (covered == 0 || prompts == null) 0
        else covered + resources.getDimensionPixelSize(R.dimen.player_prompt_gap) - prompts.paddingBottom
        markers.onControls(up, raise.coerceAtLeast(0))
    }

    /** [view]'s bottom edge in [playerView]'s coordinates. */
    private fun bottomInPlayer(view: View): Int {
        var bottom = view.bottom
        var parent = view.parent as? View
        while (parent != null && parent !== playerView) {
            bottom += parent.top
            parent = parent.parent as? View
        }
        return if (parent === playerView) bottom else playerView.height
    }

    /** The screen stays on in the app, unless Settings allows the screensaver while nothing is playing. */
    private fun updateKeepScreenOn() {
        val keepOn = !prefs.allowScreensaver || (isPlayerVisible && player.isPlaying)
        if (keepOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** Settings > Show stream info: under the title while the controls are up, plain words first, then the detail. */
    private fun updateStreamInfo() {
        val plain = playerView.findViewById<TextView?>(R.id.player_stream_info) ?: return
        val detail = playerView.findViewById<TextView?>(R.id.player_stream_detail) ?: return
        val video = player.videoFormat
        plain.isVisible = prefs.showStreamInfo && nowPlaying.meta != null
        detail.isVisible = plain.isVisible && video != null
        if (!plain.isVisible) return

        // What actually reaches the screen, so HDR off can be checked.
        val hdr = when {
            playback.dvBaseLayer -> "HDR10"
            video?.sampleMimeType == androidx.media3.common.MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            video?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_ST2084 -> "HDR10"
            video?.colorInfo?.colorTransfer == C.COLOR_TRANSFER_HLG -> "HLG"
            else -> null
        }
        val audio = player.audioFormat
        // "Atmos" only while the original Atmos track plays (direct play, or copied by the server).
        val stream = playback.playingAudioStream()
        val atmos = AudioLabels.streamInfoAtmos(stream?.atmos == true, stream?.codec, audio?.sampleMimeType, playback.playsOriginal)
        plain.text = listOfNotNull(
            playback.streamDescription(),
            video?.let { StreamInfo.picture(it.width, it.height, hdr, fileIsHdr = nowPlaying.meta?.isHdr == true) },
            audio?.let { StreamInfo.sound(it.sampleMimeType, it.channelCount, atmos) }
        ).joinToString(" · ")
        if (video != null) {
            detail.text = StreamInfo.technical(
                video.width, video.height, video.codecs ?: video.sampleMimeType, video.frameRate, video.bitrate,
                audio?.sampleMimeType, audio?.channelCount ?: 0, player.videoDecoderCounters?.droppedBufferCount,
                playback.streamNotes() + "base layer of Dolby Vision 7".takeIf { playback.dvBaseLayer }
            )
        }
    }

    // =====================================================================================
    // Playback
    // =====================================================================================

    override fun play(ratingKey: String, startPosMs: Long, serverId: String?, about: ItemTitle?) {
        if (isRoomClient) {
            showMessage("You're in a room: the host picks what plays")
            return
        }
        val srv = serverById(serverId) ?: return
        // ✅ A room is scoped to one server (its viewers need that server): while hosting, only its titles play.
        val roomServer = roomServerId
        if (session.mode == SyncMode.HOST && roomServer != null && srv.clientIdentifier != roomServer) {
            val name = serverById(roomServer)?.takeIf { it.clientIdentifier == roomServer }?.name ?: "another server"
            showMessage("This room plays from $name. Pick its copy under Available on, or stop hosting to play from ${srv.name}")
            return
        }
        startItem(srv, about) {
            val meta = withContext(Dispatchers.IO) { api.fetchPlaybackMeta(srv.baseUrl, srv.accessToken, ratingKey) }
            startPlayback(srv, meta, ratingKey, meta.type, startPosMs)
        }
    }

    // ------------------- starting an item -------------------

    /** From pressing Play until the item's stream loads. One at a time: a newer start replaces it, closing the player ends it. */
    private var startJob: Job? = null

    /** What Try again does while the item itself hasn't been opened. */
    private var retryStart: (() -> Unit)? = null

    /**
     * Opens the player on the loading view at once, then runs [open]. ✅ It used to wait for the server on the browse
     * screen: nothing showed that Play was pressed, a second press started it twice, and a late reply opened the
     * player over whatever screen was up by then.
     */
    private fun startItem(server: PlexServer?, about: ItemTitle?, open: suspend () -> Unit) {
        startJob?.cancel()
        retryStart = null
        if (nowPlaying.ratingKey != null) player.pause()
        coverForNewItem(about ?: ItemTitle(""), server)
        openPlayer()
        startJob = lifecycleScope.launch {
            try {
                open()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Couldn't open the title", t)
                retryStart = { startItem(server, about, open) }
                showPlaybackProblem(PlaybackErrors.notOpened(t))
            }
        }
    }

    /** The loading view, over everything the last item left on screen. */
    private fun coverForNewItem(about: ItemTitle, server: PlexServer?) {
        pictureShown = false
        spinner.hideNow()
        skipBar.hideNow()
        touchSeekOverlay?.hideAll()
        seekThumbJob?.cancel()
        seekThumb.hideNow()
        controls.hideNow()
        playerCover.showLoading(about, server)
    }

    /** Local playback (not following a host), from [startPosMs]; a downloaded copy plays when there is one. */
    private fun startPlayback(server: PlexServer, meta: PlexPlaybackMeta, ratingKey: String, type: String?, startPosMs: Long) {
        if (isFinishing || isDestroyed) return

        val local = localCopyFor(server, meta)
        val uri = if (local != null) playback.localFor(server, meta, local) else playback.streamFor(server, meta).first
        nowPlaying.set(ratingKey, meta, type)
        beginItem(server, meta, uri, startPosMs, playWhenReady = true, localId = local?.id)
    }

    /**
     * The finished download of [meta] on [server], when it is the same file Plex has now. ✅ Never in a room:
     * rooms stream as they always have (a host's viewers stream anyway, and a client follows the host).
     */
    private fun localCopyFor(server: PlexServer, meta: PlexPlaybackMeta): LocalSource? {
        if (session.mode != SyncMode.NONE) return null
        return KlexDownloads.peek()?.localSource(server.clientIdentifier, meta.ratingKey, meta.partId)
    }

    /** A download played with no server: its saved metadata, no timeline, thumbnails or next episode. */
    private fun startOfflinePlayback(meta: PlexPlaybackMeta, local: LocalSource, startPosMs: Long) {
        if (isFinishing || isDestroyed) return
        val uri = playback.localFor(null, meta, local)
        nowPlaying.set(meta.ratingKey, meta, meta.type)
        beginItem(null, meta, uri, startPosMs, playWhenReady = true, localId = local.id)
    }

    override fun playDownload(id: String, startMs: Long) {
        if (session.mode != SyncMode.NONE) {
            showMessage("Downloads don't play in a room. Leave the room first")
            return
        }
        val engine = KlexDownloads.get(this)
        val r = engine.store.get(id) ?: return
        startItem(null, ItemTitle.of(r)) {
            // Its server reachable: the normal path (the copy still plays, and Plex hears about it).
            val server = servers.firstOrNull { it.clientIdentifier == r.serverId }?.takeIf { !isOffline }
            val fresh = server?.let { s ->
                withinOrNull(OFFLINE_META_TIMEOUT_MS) {
                    runCatching { api.fetchPlaybackMeta(s.baseUrl, s.accessToken, r.ratingKey) }.getOrNull()
                }
            }
            if (server != null && fresh != null && fresh.partId == r.partId) {
                startPlayback(server, fresh, r.ratingKey, fresh.type, startMs)
                return@startItem
            }
            val stored = withContext(Dispatchers.IO) {
                runCatching {
                    PlexPlaybackParser.parseXml(File(engine.store.itemDir(id), DownloadUrls.META_FILE).readText(), r.ratingKey)
                }.getOrNull()
            }
            val local = engine.localSource(r.serverId, r.ratingKey, null)
            if (stored == null || local == null) {
                stopPlayerOverlay(sendStop = false)
                showMessage("This download isn't finished yet")
                return@startItem
            }
            startOfflinePlayback(stored, local, startMs)
        }
    }

    // ------------------- downloaded copies: where you stopped -------------------

    private var localProgressId: String? = null
    private var localProgressOffline = false
    private var localProgressJob: Job? = null

    /** Keeps a download's resume point (and, offline, the report Plex gets later) while it plays. */
    private fun trackLocalProgress(id: String?, offline: Boolean) {
        localProgressJob?.cancel()
        localProgressId = id
        localProgressOffline = offline
        if (id == null) return
        localProgressJob = lifecycleScope.launch {
            while (true) {
                delay(LOCAL_PROGRESS_MS)
                saveLocalProgress(final = false)
            }
        }
    }

    /** Saves where the downloaded copy is; [final] when it's being left. */
    private fun saveLocalProgress(final: Boolean) {
        val id = localProgressId ?: return
        val engine = KlexDownloads.peek() ?: return
        val offline = localProgressOffline
        val pos = playback.positionMs
        val dur = player.duration.takeIf { it > 0 && it != C.TIME_UNSET }
        if (final) {
            localProgressJob?.cancel()
            localProgressJob = null
            localProgressId = null
        }
        if (pos <= 0L) return
        val now = System.currentTimeMillis()
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { engine.store.update(id) { OfflineProgress.afterPlay(it, pos, dur, now, queueReport = offline) } }
            engine.notifyChanged()
        }
    }

    /** Sends what was watched offline to every server that answered (best effort, in the background). */
    private fun flushOfflineProgress() {
        val engine = KlexDownloads.peek() ?: return
        if (engine.store.all().none { it.pendingReport != null }) return
        val targets = servers
        val clientId = PlexClientId.get(this)
        val plex = plexApi ?: return
        lifecycleScope.launch(Dispatchers.IO) { ProgressSync.flush(engine, plex, clientId, targets) }
    }

    /**
     * The one way an item starts, whoever picked it: the viewer, Up Next, a download or the host of a room.
     * ✅ A room's viewer had a copy of this without the resets, and went on saving progress to the last download.
     */
    private fun beginItem(server: PlexServer?, meta: PlexPlaybackMeta, uri: android.net.Uri, startPosMs: Long, playWhenReady: Boolean, localId: String?) {
        retryStart = null
        playingServer = server
        if (server != null) seekThumbs.load(server, meta)
        trackLocalProgress(localId, offline = server == null)

        controls.onNewItem()
        playerGestures?.reset()
        coverForNewItem(ItemTitle.of(meta), server)
        openPlayer()
        updateHeader()

        // ✅ The reply can arrive after the viewer left the app: it waits there, paused.
        playback.load(uri, startPosMs, playWhenReady && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
        // ✅ After load, which knows the start position: before it, the first report said 0:00.
        if (server != null) playback.startTimeline(server, meta)

        hostSync.onPlaybackStarted()
        markers.start()
        updateRoomTimeline()
    }

    /** A CLIENT starting (or switching to) the host's item. */
    override fun startSyncedPlayback(
        server: PlexServer,
        meta: PlexPlaybackMeta,
        ratingKey: String,
        type: String?,
        startPosMs: Long,
        startPlaying: Boolean
    ) {
        if (isFinishing || isDestroyed) return

        startJob?.cancel()
        val (uri, _) = playback.streamFor(server, meta)
        nowPlaying.set(ratingKey, meta, type)
        clientSync.prepareForSyncedItem()
        beginItem(server, meta, uri, startPosMs, startPlaying, localId = null)
    }

    /** Something played to its end. */
    private fun onItemEnded() {
        val server = playingServer
        val mayPlayNext = server != null && nowPlaying.isEpisode && prefs.autoPlayNext && !markers.isUpNextDismissed
        when (EndOfItem.decide(followsHost = session.mode == SyncMode.CLIENT, inFront = isInFront, mayPlayNext = mayPlayNext)) {
            EndOfItem.STAY -> Unit
            EndOfItem.NEXT_EPISODE -> server?.let { playNextEpisode(it, atEnd = true) }
            EndOfItem.CLOSE -> stopPlayerOverlay(sendStop = true)
        }
    }

    /** Next, Up Next and the end of an episode. [atEnd]: this one is over, so without a next one the player closes. */
    private fun playNextEpisode(server: PlexServer, atEnd: Boolean = false) {
        if (startJob?.isActive == true) return
        val current = nowPlaying.ratingKey ?: return
        if (!nowPlaying.isEpisode) {
            showMessage("Next is for episodes only")
            return
        }
        val show = nowPlaying.meta?.grandparentTitle
        startJob = lifecycleScope.launch {
            val next = try {
                nextEpisodes.nextFor(server, current)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Couldn't find the next episode", t)
                markers.onNoNextEpisode()
                player.pause()
                retryStart = { playNextEpisode(server, atEnd) }
                showPlaybackProblem(PlaybackErrors.notOpened(t))
                return@launch
            }
            startJob = null
            when {
                next != null -> switchToItem(server, next.ratingKey, 0L, ItemTitle.of(next, show))
                atEnd && isInFront -> stopPlayerOverlay(sendStop = true)
                else -> {
                    markers.onNoNextEpisode()
                    if (!atEnd) showMessage("This is the last episode")
                }
            }
        }
    }

    /** Replace what's playing with [ratingKey], keeping the player up (next episode, Episodes list). */
    private fun switchToItem(server: PlexServer, ratingKey: String, startPosMs: Long, about: ItemTitle?) = startItem(server, about) {
        val meta = withContext(Dispatchers.IO) { api.fetchPlaybackMeta(server.baseUrl, server.accessToken, ratingKey) }
        // IMPORTANT: keep the player visible; don't call stopPlayerOverlay()
        saveLocalProgress(final = true)
        clientSync.applyingRemoteFor(1500)
        clientSync.resetSpeed()
        // ✅ Close out the item being left (state=stopped at its position, transcoder released),
        // as stopPlayerOverlay does. Without it Plex kept a phantom session for the old episode
        // and its resume point was whatever the last 5 s tick had sent.
        playback.stopTimeline()
        playback.stopAndClear()
        startPlayback(server, meta, ratingKey, meta.type, startPosMs)
    }

    // ------------------- scrubbing thumbnails -------------------

    private lateinit var seekThumbs: SeekThumbnails
    private lateinit var seekThumbView: android.widget.ImageView
    private var seekThumbJob: Job? = null
    private lateinit var seekThumb: Fader
    private val hideSeekThumb = Runnable { seekThumb.hide() }

    /** While scrubbing the controller's time bar (D-pad or touch), the preview image above the position. */
    private fun wireSeekThumbs() {
        val bar = playerView.findViewById<KlexTimeBar?>(androidx.media3.ui.R.id.exo_progress) ?: return
        bar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                // A finger or the remote on the time bar holds the controls up.
                controls.scrubbing = true
                transportAside()
                scrubTo(position)
            }
            override fun onScrubMove(timeBar: TimeBar, position: Long) = scrubTo(position)
            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                controls.scrubbing = false
                playerView.findViewById<View?>(R.id.controller_center)?.animate()?.alpha(1f)?.setDuration(Fader.IN_MS)?.start()
                scrubbingToMs = null
                // D-pad scrubbing stops a moment after the last press; leave the image up briefly.
                seekThumbView.removeCallbacks(hideSeekThumb)
                seekThumbView.postDelayed(hideSeekThumb, 400L)
            }
            /** ✅ Touch: the preview image stands where the transport is, and used to cut its buttons in half. */
            private fun transportAside() {
                if (!isTouch || !seekThumbs.isReady) return
                playerView.findViewById<View?>(R.id.controller_center)?.animate()?.alpha(0f)?.setDuration(Fader.IN_MS)?.start()
            }
            private fun scrubTo(position: Long) {
                scrubbingToMs = position
                updateTimeLeft(position)
                showSeekThumb(bar, position)
            }
        })
    }

    /** The image for [positionMs], centred over that point of [bar] and kept inside the screen. */
    private fun showSeekThumb(bar: View, positionMs: Long, hideAfterMs: Long = 0L) {
        if (!seekThumbs.isReady || !isPlayerVisible) return
        val duration = player.duration.takeIf { it > 0L } ?: return
        seekThumbView.removeCallbacks(hideSeekThumb)
        seekThumbJob?.cancel()
        seekThumbJob = lifecycleScope.launch {
            val frame = seekThumbs.frameAt(positionMs) ?: return@launch
            if (!isPlayerVisible) return@launch
            seekThumbView.setImageBitmap(frame)

            // ✅ The skip bar has no place yet on its first skip: the picture stood at the top of the screen, cut off.
            bar.doOnLayout {
                val barLoc = IntArray(2).also(bar::getLocationInWindow)
                val parentLoc = IntArray(2).also(playerContainer::getLocationInWindow)
                val w = seekThumbView.layoutParams.width
                val h = seekThumbView.layoutParams.height
                val gap = resources.getDimensionPixelSize(R.dimen.seek_thumb_gap)
                val fraction = (positionMs.toFloat() / duration).coerceIn(0f, 1f)
                val centreX = barLoc[0] - parentLoc[0] + bar.paddingLeft + fraction * (bar.width - bar.paddingLeft - bar.paddingRight)
                val edge = resources.getDimensionPixelSize(R.dimen.player_edge)
                seekThumbView.translationX = (centreX - w / 2f).coerceIn(edge.toFloat(), (playerContainer.width - w - edge).toFloat())
                seekThumbView.translationY = (barLoc[1] - parentLoc[1] - h - gap).toFloat().coerceAtLeast(0f)
            }
            seekThumb.show()
            if (hideAfterMs > 0L) seekThumbView.postDelayed(hideSeekThumb, hideAfterMs)
        }
    }

    /**
     * A phone watches video sideways. Tablets and TVs are left alone, and the browse screens get the
     * orientation back when the player closes.
     */
    private fun applyPlayerOrientation(playing: Boolean) {
        if (!DeviceProfile.isPhone(this)) return
        requestedOrientation = if (playing) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    /** Bring the player up over the screens. The controls come with the first picture ([onPictureUp]). */
    private fun openPlayer() {
        playerView.useController = !inPip
        playerView.controllerAutoShow = false
        if (isPanelVisible) hidePanel()
        if (isPlayerVisible) return
        navRail.close()
        focusBeforePlayer = (lastContentFocus?.get() ?: currentFocus)?.let { WeakReference(it) }

        playerContainer.visibility = View.VISIBLE
        playerContainer.bringToFront()
        applyFocusBlocking()
        applyPlayerOrientation(playing = true)
        // Touch: full screen, and nothing takes focus.
        if (isTouch) controls.enterImmersive() else playerView.post { if (isPlayerVisible && playerCover.isLoading) playerCover.takeFocus() }
    }

    override fun stopPlayerForRemote() = stopPlayerOverlay(sendStop = false)

    /** Close the player. [sendStop]: this viewer's own decision, so a host's room hears of it. */
    private fun stopPlayerOverlay(sendStop: Boolean) {
        startJob?.cancel()
        startJob = null
        retryStart = null
        saveLocalProgress(final = true)
        applyPlayerOrientation(playing = false)
        val lastKey = nowPlaying.ratingKey
        clientSync.resetSpeed()
        // ✅ Also when the host or a lost room ended it: this viewer's own server kept a point seconds old, and the session.
        playback.stopTimeline()
        if (sendStop) hostSync.broadcastStop()

        markers.stop()
        skipBar.hideNow()
        seekThumbJob?.cancel()
        seekThumb.hideNow()
        seekThumbs.clear()
        // ✅ Both panels are torn down directly here rather than through hidePanel/hideRoomPanel, so
        // their shared backdrop has to go with them - left up, it sat invisible over the browse
        // screen swallowing every tap.
        panelScrimFader.hideNow()
        if (roomPanel.isVisible) roomPanel.hide()
        if (isOptionsVisible) {
            sidePanelFader.hideNow()
            panelOnPick = null
            currentPanelPage = null
            panelStack.clear()
            panelReturnFocus = null
        }
        playback.stopAndClear()
        val wasVisible = isPlayerVisible
        playerContainer.visibility = View.GONE
        playerCover.hide()
        spinner.hideNow()
        pictureShown = false
        refreshPipParams()
        controls.scrubbing = false
        controls.behindPanel = false
        controls.hideNow()
        controls.exitImmersive()
        touchSeekOverlay?.hideAll()
        playerGestures?.reset()
        hostSync.onPlaybackStopped()
        applyFocusBlocking()

        nowPlaying.clear()
        playingServer = null
        nextEpisodes.clear()
        session.peers.clear()

        if (!wasVisible) return
        val back = focusBeforePlayer?.get()
        focusBeforePlayer = null
        if (back == null || !back.isAttachedToWindow || !back.isShown || !back.requestFocus()) focusContentSoon()
        notifyPlaybackChanged(lastKey)
        // Back to browsing: an update found while watching is offered now.
        root.post { if (!isDestroyed) updates.onBrowsing() }
    }

    /**
     * Screens hidden under Details whose progress/watched state changed meanwhile, with the item
     * involved ("" = none). Refreshed when Details is popped off them.
     */
    private val staleUnderDetails = java.util.WeakHashMap<Fragment, String>()

    /**
     * Tell the screen showing that watched state or progress changed. ✅ The screens hidden under
     * Details are marked too: they used to come back with stale Continue Watching rows, progress
     * bars and watched badges after BACK.
     */
    private fun notifyPlaybackChanged(lastKey: String?) {
        // Progress and watched states changed: the merged libraries read them again.
        mergedApi.invalidate()
        (currentScreen() as? PlaybackAwareScreen)?.onPlaybackStopped(lastKey)
        supportFragmentManager.fragments
            .filter { it.id == R.id.content && it.isHidden && it is PlaybackAwareScreen }
            .forEach { staleUnderDetails[it] = lastKey ?: "" }
    }

    private fun refreshIfStale(screen: Fragment?) {
        if (screen == null) return
        val key = staleUnderDetails.remove(screen) ?: return
        if (screen.view == null || screen.isHidden) return
        (screen as? PlaybackAwareScreen)?.onPlaybackStopped(key.ifEmpty { null })
    }

    private fun stopEverythingFromUi() {
        if (isPlayerVisible) stopPlayerOverlay(sendStop = true)
        if (session.mode == SyncMode.CLIENT) disconnectSync()
    }

    /** The room is over for this device: stop what it played and say why in [message]. */
    private fun stopPlaybackBecauseRoomEnded(message: String) {
        if (isPlayerVisible) {
            clientSync.applyingRemoteFor(1200)
            clientSync.resetSpeed()
            stopPlayerOverlay(sendStop = false)
        }
        showMessage(message)
    }

    /** BACK in the player: hide the controls, else stop. A client presses BACK twice to leave the room. */
    private fun handlePlayerBack() {
        if (playerCover.isShowingProblem || (playerCover.isLoading && session.mode != SyncMode.CLIENT)) {
            leaveCover()
            return
        }

        // An auto-skip counting down: BACK stops it (the Skip prompt stays for a manual skip).
        if (markers.cancelAutoSkip()) return

        // BACK on the Up Next card dismisses it (and the auto-play for this episode), nothing more.
        if (!controls.isShown && markers.isUpNextVisible) {
            markers.dismissUpNext()
            return
        }

        if (controls.isShown) {
            controls.hide()
            playerView.requestFocus()
            return
        }

        if (session.mode == SyncMode.CLIENT) {
            // ✅ Stopping alone bounced straight back: the host's next sync restarts playback.
            val now = SystemClock.uptimeMillis()
            if (now - lastClientBackAtUptime > LEAVE_ROOM_BACK_WINDOW_MS) {
                lastClientBackAtUptime = now
                showMessage("Press BACK again to leave the room")
                return
            }
            lastClientBackAtUptime = 0L
            stopEverythingFromUi()
            return
        }

        stopPlayerOverlay(sendStop = true)
    }

    // =====================================================================================
    // Sync: socket events and server messages
    // =====================================================================================

    override fun onSocketOpen() = updateSyncUi()

    override fun shouldReconnect(terminal: Boolean): Boolean =
        !terminal && (session.mode == SyncMode.HOST || (session.mode == SyncMode.CLIENT && session.roomKey != null))

    override fun onSocketLost(reason: String, retrying: Boolean) {
        if (retrying) {
            // ✅ Keep playing; the socket retries in the background.
            updateSyncUi()
            return
        }
        // Browsing the room list: say the server is unreachable rather than "No rooms".
        val browsing = session.mode == SyncMode.NONE
        // A client whose room is gone has nothing left to follow.
        if (session.mode == SyncMode.CLIENT) stopPlaybackBecauseRoomEnded(SyncErrors.roomEnded(reason))
        disconnectSync()
        if (browsing) {
            syncAuthError = SyncErrors.unreachable(prefs.syncServerUrl, reason)
            rooms = emptyList()
            notifySyncScreen()
        }
    }

    override fun onReconnectDue() {
        when (session.mode) {
            SyncMode.NONE -> return
            SyncMode.HOST -> {
                // The server closes a host's room with its socket, so this asks for a new one.
                session.roomKey = null
                session.clientCount = 0
                // The old room's roster would otherwise keep driving pacing and the room timeline.
                session.peers.clear()
                socket.send(SyncProtocol.helloHost(roomDisplayName, roomServerId ?: server?.clientIdentifier))
            }
            SyncMode.CLIENT -> {
                val key = session.roomKey ?: return
                socket.send(SyncProtocol.helloClient(key, roomDisplayName))
            }
        }
        updateSyncUi()
    }

    override fun onSocketMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "welcome" -> onWelcome(msg)
            "notify" -> onNotify(msg)
            "peer" -> onPeer(msg)
            "hosts" -> if (session.mode != SyncMode.HOST) {
                // The server lists rooms on every server we can reach: the Sync screen shows those of every
                // signed-in source (the browsed Plex server, and each Jellyfin / Emby server).
                rooms = SyncProtocol.hostsForServers(SyncProtocol.parseHosts(msg), roomScopes().map { it.clientIdentifier })
                syncAuthError = null
                notifySyncScreen()
            }
            "auth" -> {
                val result = SyncProtocol.parseAuth(msg)
                if (result.ok) syncAuthError = null
                Log.d(SyncProtocol.TAG, "auth ok=${result.ok} servers=${result.servers.size}")
            }
            "sync" -> if (session.mode == SyncMode.CLIENT) {
                if (msg.has("stateV")) session.lastStateV = msg.optInt("stateV", session.lastStateV)
                val state = msg.optJSONObject("state")
                // posMs is correct as of hostClock (server wall clock).
                if (state != null) clientSync.onHostState(state, msg.optLong("hostClock", msg.optLong("serverTime", 0L)))
            }
            // ✅ A web host may broadcast "state" directly.
            "state" -> if (session.mode == SyncMode.CLIENT) clientSync.onHostState(msg, hostClock = 0L)
            "control" -> onControl(msg)
            "clients" -> if (session.mode != SyncMode.NONE) {
                session.setPeers(SyncProtocol.parsePeers(msg))
                refreshRoomPanel()
            }
            "error" -> onServerError(msg)
        }
    }

    private fun onWelcome(msg: JSONObject) {
        val role = msg.str("role")
        session.selfId = msg.optString("id").takeIf { it.isNotBlank() }
        // The server's first welcome (role null) only carries our peer id.
        if (role == null) return
        session.lastStateV = -1

        val wasReconnect = socket.consumeReconnect()
        val key = msg.optString("key").takeIf { it.isNotBlank() }

        when (role) {
            "host" -> {
                session.mode = SyncMode.HOST
                session.roomKey = key
                updateSyncUi()
                hostSync.onJoined()
                // The server can't hand a host its old room back, so this is a new key.
                showMessage(if (wasReconnect) "Reconnected · new room ${key ?: ""}" else "Hosting room ${key ?: ""}")
            }
            "client" -> {
                session.mode = SyncMode.CLIENT
                session.roomKey = key
                updateSyncUi()
                clientSync.startStateLoop()
                showMessage(if (wasReconnect) "Reconnected to room ${key ?: ""}" else "Joined room ${key ?: ""}")
            }
        }
    }

    private fun onNotify(msg: JSONObject) {
        val text = msg.optString("text").ifBlank { msg.optString("message").ifBlank { "(message)" } }
        val from = msg.optJSONObject("from") ?: msg.optJSONObject("by")
        // "Alice pressed pause" names Alice already.
        val name = from?.str("name")?.takeUnless { text.startsWith("$it ") }
        // Settings can keep chat off the video; it's still recorded for the room panel.
        if (prefs.showRoomChat || !isPlayerVisible) overlays.showMessage(text, name)
        // The server echoes our own messages back, so this also records what we sent.
        session.addChat(if (name != null) "$name: $text" else text)
        refreshRoomPanel()
    }

    private fun onPeer(msg: JSONObject) {
        val event = msg.optString("event")
        val peer = msg.optJSONObject("peer")
        val role = peer?.optString("role") ?: ""

        announcePeer(event, peer, role)

        if (session.mode == SyncMode.HOST && role == "client") {
            when (event) {
                "join" -> session.clientCount++
                "leave" -> session.clientCount = (session.clientCount - 1).coerceAtLeast(0)
            }
            updateSyncUi()
            return
        }

        if (session.mode == SyncMode.CLIENT && role == "host" && event == "leave") {
            clientForceDisconnect("HOST_DISCONNECTED", SyncErrors.message("HOST_DISCONNECTED"))
        }
    }

    /**
     * "Alice joined" / "Alice left" over the video, from the server's `peer` events (which reach
     * everyone in the room, so a client sees other clients come and go too).
     *
     * The server may send a null name, hence the fallbacks. Nothing is sent on the wire for this -
     * it reads an event the room already broadcasts.
     */
    private fun announcePeer(event: String, peer: JSONObject?, role: String) {
        if (session.mode == SyncMode.NONE) return
        // Our own arrival is not news to us.
        if (peer?.str("id") == session.selfId) return
        // A host leaving already ends the session with its own message; don't say it twice.
        if (session.mode == SyncMode.CLIENT && role == "host" && event == "leave") return

        val verb = when (event) {
            "join" -> "joined"
            "leave" -> "left"
            else -> return
        }
        val name = peer?.str("name") ?: if (role == "host") "The host" else "Someone"
        showMessage("$name $verb")
    }

    private fun onControl(msg: JSONObject) {
        val byId = msg.optJSONObject("by")?.optString("id")?.takeIf { it.isNotBlank() }
        if (byId != null && byId == session.selfId) return

        val action = msg.optString("action")
        val posMs = if (msg.has("posMs")) msg.optLong("posMs") else -1L
        when (session.mode) {
            SyncMode.HOST -> hostSync.onControl(action, posMs)
            SyncMode.CLIENT -> clientSync.onRemoteControl(action, posMs)
            SyncMode.NONE -> Unit
        }
    }

    private fun onServerError(msg: JSONObject) {
        val code = msg.optString("code")
        val message = SyncErrors.message(code, msg.optString("message"), jellyfin = (serverById(roomServerId))?.isMediaBrowser == true)
        if (code == "STALE_CONTROL") return

        // Browsing the room list: an auth problem is shown on the Sync screen, not as a toast.
        if (session.mode == SyncMode.NONE && code in SyncProtocol.AUTH_CODES) {
            syncAuthError = message
            rooms = emptyList()
            notifySyncScreen()
            return
        }

        if (session.mode == SyncMode.CLIENT && code in SyncProtocol.CLIENT_ROOM_END_CODES) {
            clientForceDisconnect(code, message)
            return
        }

        showMessage(message)
        if (code in SyncProtocol.SESSION_REFUSED_CODES) disconnectSync()
    }

    private fun clientForceDisconnect(code: String, message: String) {
        Log.d(SyncProtocol.TAG, "clientForceDisconnect: $code")
        rooms = rooms.filter { it.key != session.roomKey }
        stopPlaybackBecauseRoomEnded(message)
        disconnectSync()
    }

    private fun disconnectSync() {
        Log.d(SyncProtocol.TAG, "disconnectSync()")
        hostSync.stop()
        clientSync.reset()
        socket.close()
        session.reset()
        roomServerId = null
        lastClientBackAtUptime = 0L
        lastSyncNotice = null
        updateSyncUi()
        if (!isDestroyed && !isFinishing) root.post { if (!isDestroyed) updates.onBrowsing() }
    }

    private fun sendRoomMessage(text: String) {
        if (text.isBlank()) return
        socket.send(SyncProtocol.notify(text))
    }

    // ------------------- BrowseHost: sync -------------------

    override val syncStatus: SyncStatus
        get() = SyncStatus(
            mode = when (session.mode) {
                SyncMode.NONE -> "none"
                SyncMode.HOST -> "host"
                SyncMode.CLIENT -> "client"
            },
            roomKey = session.roomKey,
            statusLine = syncStatusLine(),
            clientCount = session.clientCount,
            rooms = rooms,
            channelName = session.channelName,
            serverName = roomScopes().joinToString(", ") { it.name }.ifBlank { null },
            authError = syncAuthError
        )

    override val hasSyncServer: Boolean get() = prefs.syncServerUrl.isNotBlank()

    /** False (and says so) when no sync server is set: nothing would connect. */
    private fun requireSyncServer(): Boolean {
        if (hasSyncServer) return true
        showMessage(getString(R.string.sync_server_missing))
        return false
    }

    /** The servers rooms can be on: the browsed Plex server and every Jellyfin / Emby server that loaded. */
    private fun roomScopes(): List<PlexServer> = states.values.filter { it.ready }.mapNotNull { it.server }

    /**
     * Host a room. A room is scoped to one server (its viewers need that server): with several sources the
     * host picks which first; what plays in it then comes from that server ([copyOnRoomServer]).
     */
    override fun startHosting() {
        if (session.mode != SyncMode.NONE) return
        if (!requireSyncServer()) return
        val scopes = roomScopes()
        val playing = playingServer?.takeIf { isPlayerVisible }
        when {
            // Already watching something: the room is on its server.
            playing != null -> hostOn(playing)
            scopes.size > 1 -> showOptions("Host a room on…", scopes.map { PanelOption(it.name, kindLabelOf(it)) }) { i -> hostOn(scopes[i]) }
            else -> hostOn(scopes.firstOrNull() ?: server ?: return)
        }
    }

    private fun kindLabelOf(srv: PlexServer): String = productOf(srv) ?: ""

    private fun hostOn(srv: PlexServer) {
        if (session.mode != SyncMode.NONE) return
        roomServerId = srv.clientIdentifier
        session.mode = SyncMode.HOST
        session.roomKey = null
        session.clientCount = 0
        updateSyncUi()
        socket.send(SyncProtocol.helloHost(roomDisplayName, srv.clientIdentifier))
    }

    override fun refreshRooms() {
        if (session.mode == SyncMode.HOST) return
        if (!hasSyncServer) return
        socket.send(SyncProtocol.listHosts())
    }

    override fun joinRoom(key: String) {
        if (session.mode != SyncMode.NONE) return
        if (!requireSyncServer()) return
        session.mode = SyncMode.CLIENT
        session.roomKey = key
        roomServerId = rooms.firstOrNull { it.key == key }?.serverId
        session.channelName = rooms.firstOrNull { it.key == key && it.isChannel }?.hostName?.removePrefix("📺")?.trim()
        updateSyncUi()
        socket.send(SyncProtocol.helloClient(key, roomDisplayName))
        showMessage(session.channelName?.let { "Joining $it…" } ?: "Joining room $key…")
    }

    override fun leaveRoom() {
        if (session.mode == SyncMode.CLIENT) stopEverythingFromUi() else disconnectSync()
    }

    // ------------------- ClientSyncController.Ui -------------------

    override fun findServer(serverId: String): PlexServer? =
        servers.firstOrNull { it.clientIdentifier == serverId }

    override val fallbackServer: PlexServer?
        get() = serverById(roomServerId).takeIf { roomServerId != null } ?: server ?: servers.firstOrNull()

    /** Sync progress notices ("Host changed media…", errors), shown once each rather than every second. */
    override fun setStatus(text: String) {
        if (text == lastSyncNotice) return
        lastSyncNotice = text
        showMessage(text.removePrefix("Sync: "))
    }

    override fun statusLine(): String = syncStatusLine()

    /** [named]: with the room's name in it; the room panel has that in its title. */
    private fun syncStatusLine(named: Boolean = true): String {
        return when (session.mode) {
            SyncMode.NONE -> "Not in a room"
            SyncMode.HOST -> when {
                socket.isOpen -> {
                    val c = session.clientCount
                    val viewers = "$c viewer${if (c == 1) "" else "s"}"
                    if (named) "Hosting ${session.roomKey ?: "(creating…)"} · $viewers" else viewers
                }
                socket.isReconnecting -> "Hosting · Reconnecting…"
                else -> "Hosting · Connecting…"
            }
            SyncMode.CLIENT -> when {
                socket.isOpen -> {
                    val key = session.channelName ?: session.roomKey ?: "(joining…)"
                    val hostHasMedia = session.lastHostState?.let { SyncProtocol.extractRatingKey(it) } != null
                    when {
                        !named && session.channelName != null -> if (hostHasMedia) "Playing now" else "Nothing is playing"
                        !named -> if (hostHasMedia) "Watching with the host" else "Waiting for the host…"
                        hostHasMedia -> "In room $key"
                        else -> "In room $key · Waiting for host…"
                    }
                }
                socket.isReconnecting -> "In room ${session.roomKey ?: ""} · Reconnecting…"
                else -> "Joining…"
            }
        }
    }

    private fun syncBadge(): String? = when (session.mode) {
        SyncMode.NONE -> null
        SyncMode.HOST -> if (socket.isOpen) "HOST" else "…"
        SyncMode.CLIENT -> if (socket.isOpen) "LIVE" else "…"
    }

    private fun updateSyncUi() {
        navRail.setBadge(DEST_SYNC, syncBadge())
        refreshRoomPanel()
        notifySyncScreen()
    }

    private fun notifySyncScreen() {
        if (isPlayerVisible) updateTransport()
        (currentScreen() as? SyncAwareScreen)?.onSyncChanged()
    }

    // =====================================================================================
    // Keys and focus
    // =====================================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN

        // A held OK opened a card's options: its repeats and release must not pick the first one.
        if (swallowingCenter && (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)) {
            if (event.action == KeyEvent.ACTION_UP) swallowingCenter = false
            // A fresh press means the release was missed; let it through.
            if (!(isDown && event.repeatCount == 0)) return true
            swallowingCenter = false
        }

        // ✅ An OK that opened a screen with a text field is released on that field, and a field opens the keyboard on
        // the release alone: a cast member's titles came up behind it.
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            if (isDown && event.repeatCount == 0) {
                centerPressedOn = currentFocus
            } else if (event.action == KeyEvent.ACTION_UP) {
                val pressedOn = centerPressedOn
                centerPressedOn = null
                val focus = currentFocus
                if (pressedOn != null && focus !== pressedOn && focus is EditText) return true
            }
        }

        if (isPanelVisible) {
            // Stay inside the panel (LEFT/RIGHT still move the cursor while typing); BACK closes it.
            val sideways = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
            if (sideways && !roomPanel.isTyping) return true
            return super.dispatchKeyEvent(event)
        }

        if (!isPlayerVisible) {
            if (isDown && handleRailKeys(keyCode)) return true
            return super.dispatchKeyEvent(event)
        }

        if (keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
            if (isDown) stopEverythingFromUi()
            return true
        }

        if (playerCover.isShowingProblem) {
            // Its buttons have the focus; Play on the remote means Try again.
            val play = keyCode == KeyEvent.KEYCODE_MEDIA_PLAY || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
            if (!play) return super.dispatchKeyEvent(event)
            if (isDown && event.repeatCount == 0) retryPlayback()
            return true
        }

        // Nothing to control yet; BACK (OnBackPressedCallback) stops it.
        if (playerCover.isLoading) return isDpadKey(keyCode) || isMediaKey(keyCode) || super.dispatchKeyEvent(event)

        // ✅ Media keys act on the first press. The player applies them and a client's change is sent
        // once, from onPlayWhenReadyChanged. Only D-pad keys are spent on revealing hidden controls.
        if (isMediaKey(keyCode)) {
            if (isDown) {
                skipBar.hideNow()
                controls.show()
            }
            // ✅ Straight to the player: on touch nothing in it has the focus, and the key only showed the controls.
            if (playerView.dispatchKeyEvent(event)) return true
        }

        // With the controls hidden, OK acts on a Skip / Up Next prompt instead of revealing them.
        val isOk = keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
        if (isOk && !controls.isShown && (markers.isUpNextVisible || markers.isSkipVisible)) {
            if (isDown && event.repeatCount == 0) {
                if (markers.isUpNextVisible) markers.playNextNow() else markers.skip()
            }
            return true
        }

        // With the controls hidden, LEFT / RIGHT skip back / forward by the Settings amounts and show only the
        // progress bar. Holding repeats at a steady pace. UP, DOWN and OK still bring up the controls.
        val sideways = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (sideways && !controls.isShown) {
            if (isDown) {
                val now = SystemClock.uptimeMillis()
                if (event.repeatCount == 0 || now - lastSkipAtUptime >= SKIP_REPEAT_MS) {
                    lastSkipAtUptime = now
                    skipFromRemote(forward = keyCode == KeyEvent.KEYCODE_DPAD_RIGHT)
                }
            }
            return true
        }

        if (isDown && isDpadKey(keyCode) && !controls.isShown) {
            showControlsAndFocus()
            return true
        }

        // Up from the timeline reaches a visible Skip Intro / Up Next prompt.
        if (isDown && keyCode == KeyEvent.KEYCODE_DPAD_UP &&
            currentFocus?.id == androidx.media3.ui.R.id.exo_progress && markers.requestPromptFocus()
        ) {
            return true
        }

        val handled = super.dispatchKeyEvent(event)
        if (isDown && isDpadKey(keyCode)) {
            playerView.post { ensureControllerKeepsFocus() }
        }
        return handled
    }

    /** LEFT off the edge of a screen opens the menu; RIGHT out of the menu returns where you were. */
    private fun handleRailKeys(keyCode: Int): Boolean {
        val focus = currentFocus
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                // Moving past the top or bottom of the menu must not fall through to the screen behind it.
                if (!navRail.contains(focus)) return false
                if (focus != null && navRail.moveVertically(focus, down = keyCode == KeyEvent.KEYCODE_DPAD_DOWN)) return true
                val direction = if (keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
                return focus?.focusSearch(direction)?.let { !navRail.contains(it) } ?: true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (focus == null || !isDescendant(focus, content)) return false
                val next = focus.focusSearch(View.FOCUS_LEFT)
                if (next != null && isDescendant(next, content) && isBeside(focus, next)) return false
                navRail.focusSelected()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (!navRail.contains(focus)) return false
                val back = lastContentFocus?.get()
                if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) return true
                content.requestFocus()
                return true
            }
        }
        return false
    }

    private fun isBeside(focus: View, next: View): Boolean {
        val from = Rect().also { focus.getDrawingRect(it); content.offsetDescendantRectToMyCoords(focus, it) }
        val to = Rect().also { next.getDrawingRect(it); content.offsetDescendantRectToMyCoords(next, it) }
        return ScreenEdge.isBeside(from.left, from.top, from.bottom, to.right, to.top, to.bottom)
    }

    /**
     * A normal seek, like ⏪ / ⏩: the timeline reports it, and a room client's seek goes to the host as
     * before. The bar shows where it landed.
     */
    private fun skipFromRemote(forward: Boolean, showAmount: Boolean = true) {
        if (player.currentMediaItem == null) return
        // The bar takes the place of controls that are still fading out.
        if (!controls.isShown) controls.hideNow()
        val before = player.currentPosition
        if (forward) viewPlayer.seekForward() else viewPlayer.seekBack()
        skipBar.onSkip(player.currentPosition - before, chapterStarts(player.duration), showAmount)
        findViewById<View?>(R.id.skipBarTimeBar)?.let { bar -> showSeekThumb(bar, player.currentPosition, hideAfterMs = SKIP_THUMB_MS) }
    }

    private fun isDpadKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER

    private fun isMediaKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PLAY ||
            keyCode == KeyEvent.KEYCODE_MEDIA_PAUSE ||
            keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
            keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
            keyCode == KeyEvent.KEYCODE_HEADSETHOOK

    private fun showControlsAndFocus() {
        skipBar.hideNow()
        controls.show()
        playerView.post {
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
                ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress)?.requestFocus()
        }
    }

    private fun focusPlayerControlsNow() {
        // ✅ Touch: nothing in the player takes focus from code either (see clearTouchModeFocus).
        if (isTouch) return
        if (playerCover.isShowingProblem || playerCover.isLoading) {
            playerCover.takeFocus()
            return
        }
        val target = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)
            ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress)

        if (target == null) {
            playerView.requestFocus()
            return
        }
        target.isFocusable = true
        target.isFocusableInTouchMode = true
        target.requestFocus()
    }

    private fun ensureControllerKeepsFocus() {
        if (isTouch) return
        val controller = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller) ?: return
        // A focused Skip / Up Next prompt is outside the controller but a valid place for focus.
        if (!isDescendant(currentFocus, controller) && !markers.isPromptFocused) focusPlayerControlsNow()
    }

    private fun isDescendant(child: View?, parent: View): Boolean {
        var v: View? = child
        while (v != null) {
            if (v === parent) return true
            v = v.parent as? View
        }
        return false
    }
}
