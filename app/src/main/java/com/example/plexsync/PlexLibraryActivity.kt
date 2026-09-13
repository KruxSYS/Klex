package com.example.plexsync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.paging.LoadState
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.playback.NextEpisodeResolver
import com.example.plexsync.playback.NowPlaying
import com.example.plexsync.playback.PlaybackController
import com.example.plexsync.sync.ClientSyncController
import com.example.plexsync.sync.HostRow
import com.example.plexsync.sync.HostSyncController
import com.example.plexsync.sync.SyncMode
import com.example.plexsync.sync.SyncProtocol
import com.example.plexsync.sync.SyncSession
import com.example.plexsync.sync.SyncSocket
import com.example.plexsync.sync.str
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * The whole TV UI: sidebar (servers, libraries, sync buttons), poster grid with A–Z bar, player
 * overlay, host list, and remote-key routing. Playback lives in [PlaybackController]; room sync in
 * [SyncSocket], [HostSyncController] and [ClientSyncController].
 */
@UnstableApi
class PlexLibraryActivity : AppCompatActivity(), SyncSocket.Listener, ClientSyncController.Ui {

    companion object {
        private const val TAG = "PlexLibrary"
        private const val SEEK_STEP_MS = 30_000L
        private const val LEAVE_ROOM_BACK_WINDOW_MS = 2000L
        private const val MESSAGE_VISIBLE_MS = 2500L
    }

    // ------------------- views -------------------
    private lateinit var drawer: DrawerLayout
    private lateinit var status: TextView
    private lateinit var serversList: RecyclerView
    private lateinit var sectionsList: RecyclerView
    private lateinit var grid: RecyclerView
    private lateinit var alphaBar: RecyclerView
    private lateinit var playerView: PlayerView
    private lateinit var playerContainer: View
    private lateinit var btnStartHost: TextView
    private lateinit var btnListHosts: TextView
    private lateinit var pickOverlay: View
    private lateinit var pickTitle: TextView
    private lateinit var pickSubtitle: TextView
    private lateinit var pickList: RecyclerView
    private var nowPlayingOverlayTv: TextView? = null
    private var clientsOverlayTv: TextView? = null
    private var msgOverlayTv: TextView? = null

    private lateinit var alphaAdapter: AlphaAdapter
    private lateinit var serversAdapter: SidebarAdapter<PlexServer>
    private lateinit var sectionsAdapter: SidebarAdapter<PlexSection>
    private lateinit var mediaAdapter: MediaPagingAdapter
    private lateinit var pickAdapter: PickListAdapter

    // ------------------- plex -------------------
    private lateinit var api: PlexApi
    private lateinit var repo: PlexRepository

    // ✅ keep the fetched servers so we can find the host's Plex server by serverId
    private var allServers: List<PlexServer> = emptyList()
    private var selectedServer: PlexServer? = null
    private var selectedSection: PlexSection? = null
    private var pagingJob: Job? = null

    // ------------------- playback -------------------
    private lateinit var playback: PlaybackController
    private val player: ExoPlayer get() = playback.player
    private lateinit var nextEpisodes: NextEpisodeResolver
    private val nowPlaying = NowPlaying()
    private var nextInProgress = false

    // ------------------- sync -------------------
    private val session = SyncSession()
    private lateinit var socket: SyncSocket
    private lateinit var hostSync: HostSyncController
    private lateinit var clientSync: ClientSyncController

    // ------------------- navigation / focus -------------------
    private var lastGridFocusedPos = RecyclerView.NO_POSITION
    private var lastPlayedGridPos = RecyclerView.NO_POSITION
    private var libraryChangedOnThisClose = false
    private var swallowDpadUntilUptime = 0L
    private var pickReturnFocus: View? = null
    private var lastShowRatingKey: String? = null
    private var lastShowTitle: String? = null
    private var lastPickedEpisodeRatingKey: String? = null
    private var lastPickedSeasonRatingKey: String? = null
    private var returnToEpisodePickerOnExit = false
    private var launchingChildActivity = false
    private var lastClientBackAtUptime = 0L

    private var prevControllerTimeoutMs: Int? = null
    private var prevControllerHideOnTouch: Boolean? = null
    private var closeKeyboardOverlay: (() -> Unit)? = null

    override val isPlayerVisible: Boolean
        get() = playerContainer.visibility == View.VISIBLE

    // ------------------- show picker -------------------
    private val showPickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            launchingChildActivity = false
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult

            val srv = selectedServer ?: return@registerForActivityResult
            val episodeKey = result.data?.getStringExtra(ShowPickerActivity.RESULT_EPISODE_RATINGKEY)
            if (episodeKey.isNullOrBlank()) return@registerForActivityResult

            returnToEpisodePickerOnExit = true
            lastPickedSeasonRatingKey = result.data?.getStringExtra(ShowPickerActivity.RESULT_SEASON_RATINGKEY)
            lastPickedEpisodeRatingKey = episodeKey
            playRatingKey(srv, episodeKey)
        }

    // =====================================================================================
    // Lifecycle
    // =====================================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_plex_library)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        bindViews()
        setupAlphaBar()
        setupDrawer()
        setupBackHandling()

        val plexToken = getSharedPreferences("plex", MODE_PRIVATE).getString("plexToken", "") ?: ""
        if (plexToken.isBlank()) {
            status.text = "Missing Plex token"
            finish()
            return
        }

        val clientId = PlexClientId.get(this)
        api = PlexApi(plexToken, clientId)
        repo = PlexRepository(api)
        playback = PlaybackController(this, lifecycleScope, clientId) { isPlayerVisible }
        nextEpisodes = NextEpisodeResolver(api, lifecycleScope)
        socket = SyncSocket(SyncProtocol.URL, lifecycleScope, this)
        hostSync = HostSyncController(
            scope = lifecycleScope,
            session = session,
            socket = socket,
            playback = playback,
            nowPlaying = nowPlaying,
            currentServer = { selectedServer },
            isPlayerVisible = { isPlayerVisible },
            onRemoteStop = { stopPlayerOverlay(sendStop = false) }
        )
        clientSync = ClientSyncController(lifecycleScope, session, socket, playback, nowPlaying, api, this)

        setupSidebar()
        setupGrid()
        setupPlayer()
        setupSyncButtons()

        updateSyncUi()
        loadServersAndInitialLibrary()
    }

    override fun onStart() {
        super.onStart()
        if (!::playback.isInitialized) return

        if (playerView.player == null) playerView.player = player

        // ✅ onStop cancels the periodic loops; bring back the ones the current state still needs.
        playback.resumeTimelineIfNeeded()
        socket.ensureClockLoop()
        hostSync.resumeLoopsIfNeeded()
        clientSync.resumeLoopsIfNeeded()
    }

    override fun onStop() {
        super.onStop()
        if (!::playback.isInitialized) return

        // ✅ Cancel anything that could start playback after backgrounding.
        // (Not pagingJob: cancelling its collector froze the grid's paging after returning.)
        hostSync.pauseLoops()
        clientSync.pauseLoops()
        playback.pauseTimeline()

        // ✅ Leave sync while backgrounded (but not when opening our own show picker).
        if (!launchingChildActivity && !isChangingConfigurations) {
            if (session.mode != SyncMode.NONE) {
                stopPlaybackBecauseWsDisconnected("background")
                disconnectSync()
            } else {
                socket.close("background")
            }
        }

        // ✅ Keep the player alive. Just pause + detach from the view.
        try {
            player.pause()
            player.playWhenReady = false
            // Detach view to avoid surface issues on TV backgrounding
            playerView.player = null
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        if (::playback.isInitialized) {
            msgOverlayTv?.removeCallbacks(hideMessageAlert)
            disconnectSync()
            // Report "stopped" if we're being destroyed mid-playback, so the resume point is saved.
            playback.stopTimeline(sendStop = isPlayerVisible)
            playerView.player = null
            playback.release()
            socket.release()
        }
        super.onDestroy()
    }

    // =====================================================================================
    // Setup
    // =====================================================================================

    private fun <T : View> req(id: Int): T =
        findViewById(id) ?: error("Missing view: ${resources.getResourceName(id)}")

    private fun bindViews() {
        drawer = req(R.id.drawer)

        pickOverlay = req(R.id.pickOverlay)
        pickTitle = req(R.id.pickTitle)
        pickSubtitle = req(R.id.pickSubtitle)
        pickList = req(R.id.pickList)
        pickAdapter = PickListAdapter(emptyList())
        pickList.layoutManager = LinearLayoutManager(this)
        pickList.adapter = pickAdapter
        pickOverlay.visibility = View.GONE

        status = req(R.id.status)
        serversList = req(R.id.serversList)
        sectionsList = req(R.id.sectionsList)
        grid = req(R.id.grid)
        alphaBar = req(R.id.alphaBar)

        playerView = req(R.id.playerView)
        nowPlayingOverlayTv = playerView.findViewById(R.id.exo_now_playing)
        clientsOverlayTv = playerView.findViewById(R.id.exo_clients)
        playerContainer = req(R.id.playerContainer)

        btnStartHost = req(R.id.btnStartHost)
        btnListHosts = req(R.id.btnListHosts)
    }

    private fun setupDrawer() {
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)

        drawer.addDrawerListener(object : DrawerLayout.DrawerListener {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {}
            override fun onDrawerStateChanged(newState: Int) {}

            override fun onDrawerClosed(drawerView: View) {
                // Drop the D-pad repeat that would otherwise leak into the grid.
                swallowDpadFor(180)
                grid.post {
                    grid.stopScroll()
                    if (!libraryChangedOnThisClose && lastGridFocusedPos != RecyclerView.NO_POSITION) {
                        focusGridPosition(lastGridFocusedPos)
                    } else {
                        grid.requestFocus()
                    }
                    libraryChangedOnThisClose = false
                }
            }

            override fun onDrawerOpened(drawerView: View) {
                val selectedPos = sectionsAdapter.getSelectedIndex()
                if (selectedPos >= 0 && selectedPos < sectionsAdapter.itemCount) {
                    focusRowAt(sectionsList, selectedPos)
                    return
                }
                when {
                    sectionsAdapter.itemCount > 0 -> focusFirstItem(sectionsList)
                    serversAdapter.itemCount > 0 -> focusFirstItem(serversList)
                    else -> btnStartHost.requestFocus()
                }
            }
        })
    }

    /** ✅ The only BACK handler: predictive back (targetSdk 36) doesn't deliver KEYCODE_BACK to key listeners. */
    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    isOverlayVisible() -> hidePickOverlay()
                    isPlayerVisible -> handlePlayerBack()
                    drawer.isDrawerOpen(GravityCompat.START) -> closeSidebar()
                    else -> openSidebar()
                }
            }
        })
    }

    private fun setupSidebar() {
        serversAdapter = SidebarAdapter(
            items = emptyList(),
            toText = { it.name },
            onClick = { server ->
                selectedServer = server
                mediaAdapter.setThumbContext(server.baseUrl, server.accessToken)
                status.text = "Server: ${server.name} (loading libraries...)"
                loadSections(server, keepSidebarOpen = true)
            }
        )

        sectionsAdapter = SidebarAdapter(
            items = emptyList(),
            toText = { "${it.title} (${it.type})" },
            onClick = { section ->
                selectedSection = section
                val srv = selectedServer
                if (srv != null) {
                    status.text = "Library: ${section.title} (loading...)"
                    closeSidebar()
                    loadSectionPaged(srv, section)
                } else {
                    status.text = "No server selected"
                }
            }
        )

        serversList.layoutManager = LinearLayoutManager(this)
        serversList.adapter = serversAdapter

        sectionsList.layoutManager = LinearLayoutManager(this)
        sectionsList.adapter = sectionsAdapter
    }

    private fun setupAlphaBar() {
        val letters = buildList {
            add("#")
            for (c in 'A'..'Z') add(c.toString())
        }

        alphaAdapter = AlphaAdapter(letters) { letter ->
            val srv = selectedServer
            val sec = selectedSection
            if (srv == null || sec == null) {
                status.text = "Pick server + library first"
                return@AlphaAdapter
            }

            lifecycleScope.launch {
                try {
                    val startIndex = withContext(Dispatchers.IO) {
                        api.findStartForLetter(
                            serverBaseUrl = srv.baseUrl,
                            serverToken = srv.accessToken,
                            sectionKey = sec.key,
                            letter = letter,
                            pageSize = 120
                        )
                    }
                    grid.post { focusGridPosition(startIndex) }
                } catch (c: CancellationException) {
                    throw c
                } catch (t: Throwable) {
                    Log.e(TAG, "A-Z jump failed", t)
                }
            }
        }

        alphaBar.layoutManager = LinearLayoutManager(this)
        alphaBar.adapter = alphaAdapter
    }

    private fun setupGrid() {
        val spanCount = (resources.displayMetrics.widthPixels / resources.displayMetrics.density / 220f)
            .toInt()
            .coerceIn(2, 6)

        grid.layoutManager = GridLayoutManager(this, spanCount)

        mediaAdapter = MediaPagingAdapter { item, pos -> onMediaClicked(item, pos) }
        grid.adapter = mediaAdapter

        grid.addOnChildAttachStateChangeListener(object : RecyclerView.OnChildAttachStateChangeListener {
            override fun onChildViewAttachedToWindow(view: View) {
                view.onFocusChangeListener = View.OnFocusChangeListener { v, hasFocus ->
                    if (hasFocus) {
                        val pos = grid.getChildAdapterPosition(v)
                        if (pos != RecyclerView.NO_POSITION) lastGridFocusedPos = pos
                    }
                }
            }

            override fun onChildViewDetachedFromWindow(view: View) {}
        })

        grid.post { grid.requestFocus() }
        grid.addItemDecoration(SpacesItemDecoration(16))

        lifecycleScope.launch {
            mediaAdapter.loadStateFlow
                .distinctUntilChangedBy { it.refresh }
                .collectLatest { state ->
                    when (val r = state.refresh) {
                        is LoadState.Loading -> status.text = "Loading items..."
                        is LoadState.Error -> status.text =
                            "Load error: ${r.error::class.java.simpleName}: ${r.error.message ?: "(no message)"}"
                        is LoadState.NotLoading -> status.text = "${selectedSection?.title ?: "Library"} • Ready"
                    }
                }
        }
    }

    private fun setupPlayer() {
        playerView.player = player

        playerContainer.setOnClickListener { focusPlayerControlsNow() }
        playerContainer.setOnTouchListener { _, _ -> true }

        playerView.post { wireControllerButtons() }

        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlayerVisible) playback.reportTimelineNow()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) {
                    clientSync.onLocalPlayWhenReadyChanged(playWhenReady)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (isPlayerVisible) playback.reportTimelineNow()
                // Clients follow the host to the next item; they never advance on their own.
                if (playbackState == Player.STATE_ENDED && session.mode != SyncMode.CLIENT) {
                    val srv = selectedServer
                    if (srv != null && nowPlaying.isEpisode) playNextEpisodeIfAvailable(srv)
                }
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
            (playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress) as? DefaultTimeBar)
                ?.setKeyTimeIncrement(SEEK_STEP_MS)
            playerView.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)
                ?.setAnimationEnabled(false)
        }

        playerView.controllerShowTimeoutMs = 5000
        playerView.controllerAutoShow = false
        playerView.useController = true

        ensureMessageOverlay()
    }

    /** The custom transport buttons in tv_controller.xml (their focus chain is defined there). */
    private fun wireControllerButtons() {
        playerView.findViewById<View?>(R.id.exo_sub)?.setOnClickListener { button ->
            // Toggle by flipping the TRACK_TYPE_TEXT disabled state; dim the icon while subtitles are off.
            val cur = player.trackSelectionParameters
            val nowDisabled = !cur.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            player.trackSelectionParameters = cur.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, nowDisabled)
                .build()
            button.alpha = if (nowDisabled) 0.45f else 1f
        }

        playerView.findViewById<View?>(R.id.exo_nextep)?.asTvButton {
            if (session.mode == SyncMode.CLIENT) {
                showMessageAlert("Host controls playback")
                return@asTvButton
            }
            val srv = selectedServer ?: return@asTvButton
            playNextEpisodeIfAvailable(srv)
        }

        playerView.findViewById<View?>(R.id.exo_stop)?.asTvButton { stopEverythingFromUi() }

        playerView.findViewById<View?>(R.id.exo_ping)?.asTvButton {
            openKeyboardOverlay { message -> sendRoomMessage(message) }
        }

        playerView.findViewById<View?>(R.id.exo_sleep)?.asTvButton { sendRoomMessage("i am feeling sleepy") }
    }

    private fun View.asTvButton(onClick: () -> Unit) {
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setOnClickListener { onClick() }
        clickOnDpadCenter()
    }

    private fun setupSyncButtons() {
        btnStartHost.setOnClickListener {
            // In any sync state (including connecting or reconnecting) this button is DISCONNECT.
            if (session.mode != SyncMode.NONE) {
                disconnectSync()
                return@setOnClickListener
            }
            session.mode = SyncMode.HOST
            session.roomKey = null
            session.clientCount = 0
            updateSyncUi()
            socket.send(SyncProtocol.helloHost())
        }

        btnListHosts.setOnClickListener {
            if (session.mode == SyncMode.HOST) return@setOnClickListener
            socket.send(SyncProtocol.listHosts())
            status.text = "Sync: Fetching hosts..."
        }

        btnStartHost.clickOnDpadCenter()
        btnListHosts.clickOnDpadCenter()
    }

    // =====================================================================================
    // Library
    // =====================================================================================

    private fun loadServersAndInitialLibrary() {
        status.text = "Loading Plex servers..."
        lifecycleScope.launch {
            try {
                val servers = withContext(Dispatchers.IO) { api.fetchServers() }
                if (servers.isEmpty()) {
                    status.text = "No Plex servers found"
                    return@launch
                }

                allServers = servers
                serversAdapter.submit(servers)
                focusFirstItem(serversList)

                val first = servers.first()
                selectedServer = first
                status.text = "Server: ${first.name} (loading libraries...)"
                loadSections(first, keepSidebarOpen = true)
                openSidebar()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading servers", t)
                status.text = "Failed loading servers: ${t.message ?: "(no message)"}"
            }
        }
    }

    private fun loadSections(server: PlexServer, keepSidebarOpen: Boolean) {
        lifecycleScope.launch {
            try {
                status.text = "Loading libraries for ${server.name}..."

                // ✅ Race every connection at once instead of waiting out each dead one in turn.
                val (updatedServer, sections) = withContext(Dispatchers.IO) {
                    api.fetchSectionsWithFallback(server)
                }

                if (sections.isEmpty()) {
                    status.text = "No libraries on server ${server.name}"
                    return@launch
                }

                selectedServer = updatedServer
                // Keep the working URL for sync lookups by server id as well.
                allServers = allServers.map { if (it.clientIdentifier == updatedServer.clientIdentifier) updatedServer else it }
                mediaAdapter.setThumbContext(updatedServer.baseUrl, updatedServer.accessToken)

                sectionsAdapter.submit(sections)
                serversAdapter.setSelected { it.clientIdentifier == updatedServer.clientIdentifier }

                selectedSection = null
                sectionsAdapter.clearSelection()

                status.text = "Select a library..."

                if (keepSidebarOpen) openSidebar()
                focusFirstItem(sectionsList)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Failed loading sections", t)
                status.text = "Failed loading libraries: ${t.message ?: "(no message)"}"
            }
        }
    }

    private fun loadSectionPaged(server: PlexServer, section: PlexSection) {
        pagingJob?.cancel()
        mediaAdapter.setThumbContext(server.baseUrl, server.accessToken)
        resetGridToTop()

        pagingJob = lifecycleScope.launch {
            repo.pagedSection(
                serverBaseUrl = server.baseUrl,
                serverToken = server.accessToken,
                sectionKey = section.key
            ).collectLatest { pagingData ->
                mediaAdapter.submitData(pagingData)
            }
        }
    }

    private fun onMediaClicked(item: PlexMediaItem, clickedPos: Int) {
        val srv = selectedServer ?: run {
            status.text = "Pick a server first"
            return
        }

        lastPlayedGridPos = clickedPos

        if (item.type == "show") {
            lastShowRatingKey = item.ratingKey
            lastShowTitle = item.title
            lastPickedEpisodeRatingKey = null
            returnToEpisodePickerOnExit = false
            launchShowPicker(srv, item.ratingKey, item.title, restoreSeasonKey = null, restoreEpisodeKey = null)
        } else {
            playRatingKey(srv, item.ratingKey)
        }
    }

    private fun reopenEpisodePicker() {
        // Never launch the picker from the background (e.g. playback stopped because Home left the room).
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
        val srv = selectedServer ?: return
        val showKey = lastShowRatingKey ?: return
        launchShowPicker(srv, showKey, lastShowTitle ?: "", lastPickedSeasonRatingKey, lastPickedEpisodeRatingKey)
    }

    private fun launchShowPicker(
        server: PlexServer,
        showKey: String,
        showTitle: String,
        restoreSeasonKey: String?,
        restoreEpisodeKey: String?
    ) {
        val intent = Intent(this, ShowPickerActivity::class.java).apply {
            putExtra(ShowPickerActivity.EXTRA_SERVER_BASEURL, server.baseUrl)
            putExtra(ShowPickerActivity.EXTRA_SERVER_TOKEN, server.accessToken)
            putExtra(ShowPickerActivity.EXTRA_SHOW_RATINGKEY, showKey)
            putExtra(ShowPickerActivity.EXTRA_SHOW_TITLE, showTitle)
            if (restoreSeasonKey != null) putExtra(ShowPickerActivity.EXTRA_RESTORE_SEASON_RATINGKEY, restoreSeasonKey)
            if (restoreEpisodeKey != null) putExtra(ShowPickerActivity.EXTRA_RESTORE_EPISODE_RATINGKEY, restoreEpisodeKey)
        }
        launchingChildActivity = true
        showPickerLauncher.launch(intent)
    }

    // =====================================================================================
    // Playback
    // =====================================================================================

    private fun playRatingKey(server: PlexServer, ratingKey: String) {
        lifecycleScope.launch {
            try {
                val meta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, ratingKey)
                }
                startPlayback(server, meta, ratingKey, meta.type)
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Play failed", t)
                status.text = "Play failed: ${t.message ?: "(no message)"}"
            }
        }
    }

    /** Local playback (not following a host). */
    private fun startPlayback(
        server: PlexServer,
        meta: PlexPlaybackMeta,
        ratingKey: String,
        type: String?,
        promptResume: Boolean = true
    ) {
        if (isFinishing || isDestroyed) return

        val (uri, _) = playback.streamFor(server, meta)
        nowPlaying.set(ratingKey, meta, type)
        nextEpisodes.prefetch(server, meta)
        playback.startTimeline(server, meta)

        playerView.useController = true
        playerView.controllerAutoShow = false
        playerView.controllerShowTimeoutMs = 5000

        // ✅ Ask first, then load once at the chosen position. Loading before the prompt started a
        // second transcode and played from 0 behind the dialog (and a host broadcast that to the room).
        val resumeMs = meta.viewOffsetMs ?: 0L
        val resumeTo = if (promptResume && resumeMs >= 15_000L) resumeMs else 0L

        playWithResumePrompt(resumeTo) { startPosMs ->
            if (isFinishing || isDestroyed) return@playWithResumePrompt
            playback.load(uri, startPosMs, playWhenReady = true)
            if (session.mode == SyncMode.HOST) hostSync.sendStateNow()
        }

        showPlayerUi()
        hostSync.onPlaybackStarted()
        updateClientsOverlay()
        updateNowPlayingOverlay()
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

        val (uri, mode) = playback.streamFor(server, meta)
        playback.startTimeline(server, meta)
        nowPlaying.set(ratingKey, meta, type)

        // A synced item never returns to a locally-opened episode picker.
        returnToEpisodePickerOnExit = false
        clientSync.prepareForSyncedItem()

        playback.load(uri, startPosMs, startPlaying)

        showPlayerUi()
        status.text = "Sync: Playing • ${meta.title} • $mode"
        updateNowPlayingOverlay()
        updateClientsOverlay()
    }

    private fun playWithResumePrompt(resumeToMs: Long, startNow: (startPosMs: Long) -> Unit) {
        // No useful resume point: just start from the beginning.
        if (resumeToMs <= 0L) {
            startNow(0L)
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Resume playback?")
            .setMessage("Continue from ${fmtMs(resumeToMs)}")
            .setCancelable(false)
            .setPositiveButton("Resume") { d, _ ->
                d.dismiss()
                startNow(resumeToMs)
            }
            .setNegativeButton("Start Over") { d, _ ->
                d.dismiss()
                startNow(0L)
            }
            .show()
    }

    private fun playNextEpisodeIfAvailable(server: PlexServer) {
        if (nextInProgress) return
        val cur = nowPlaying.ratingKey ?: return
        if (!nowPlaying.isEpisode) {
            showMessageAlert("Next is for episodes only")
            return
        }

        nextInProgress = true
        lifecycleScope.launch {
            try {
                val nextKey = nextEpisodes.nextFor(server, cur)
                if (nextKey.isNullOrBlank()) {
                    // IMPORTANT: do NOT stop/hide the player here
                    showMessageAlert("No next episode found")
                    return@launch
                }

                val nextMeta = withContext(Dispatchers.IO) {
                    api.fetchPlaybackMeta(server.baseUrl, server.accessToken, nextKey)
                }

                // IMPORTANT: keep the playerContainer visible; don't call stopPlayerOverlay()
                clientSync.applyingRemoteFor(1500)
                clientSync.resetSpeed()
                playback.stopAndClear()

                // No resume prompt when rolling on to the next episode.
                startPlayback(server, nextMeta, nextKey, nextMeta.type, promptResume = false)
                // BACK should reopen the picker on the episode now playing, not the one first picked.
                if (!lastShowRatingKey.isNullOrBlank()) {
                    lastPickedEpisodeRatingKey = nextKey
                    lastPickedSeasonRatingKey = nextMeta.parentRatingKey
                }
                showMessageAlert("Playing next episode")
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                Log.e(TAG, "Next episode failed", t)
                showMessageAlert("Next failed: ${t.message ?: "error"}")
            } finally {
                nextInProgress = false
            }
        }
    }

    /** Bring the player up over the library and take focus off the grid. */
    private fun showPlayerUi() {
        playerContainer.visibility = View.VISIBLE
        playerContainer.bringToFront()
        setLibraryInteractive(false)

        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED)

        playerView.post {
            playerView.requestFocus()
            playerView.showController()
            focusPlayerControlsNow()
        }
    }

    private fun setLibraryInteractive(enabled: Boolean) {
        for (rv in listOf(grid, alphaBar)) {
            if (!enabled) rv.clearFocus()
            rv.isEnabled = enabled
            rv.isFocusable = enabled
            rv.isFocusableInTouchMode = enabled
        }
    }

    override fun stopPlayerForRemote() = stopPlayerOverlay(sendStop = false)

    /** Close the player. [sendStop] reports a deliberate stop to Plex and, when hosting, to the room. */
    private fun stopPlayerOverlay(sendStop: Boolean) {
        clientSync.resetSpeed()
        playback.stopTimeline(sendStop = sendStop)
        if (sendStop) hostSync.broadcastStop()

        playback.stopAndClear()
        playerContainer.visibility = View.GONE
        hostSync.onPlaybackStopped()
        setLibraryInteractive(true)

        nowPlaying.clear()
        updateNowPlayingOverlay()

        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)

        if (returnToEpisodePickerOnExit && !lastShowRatingKey.isNullOrBlank()) {
            returnToEpisodePickerOnExit = false
            reopenEpisodePicker()
            return
        }

        when {
            lastPlayedGridPos != RecyclerView.NO_POSITION -> focusGridPosition(lastPlayedGridPos)
            lastGridFocusedPos != RecyclerView.NO_POSITION -> focusGridPosition(lastGridFocusedPos)
            else -> grid.requestFocus()
        }

        session.peers.clear()
        updateNowPlayingOverlay()
        updateClientsOverlay()
    }

    private fun stopEverythingFromUi() {
        if (isPlayerVisible) {
            stopPlayerOverlay(sendStop = session.mode == SyncMode.HOST && socket.isOpen)
        }
        if (session.mode == SyncMode.CLIENT) disconnectSync()
    }

    private fun stopPlaybackBecauseWsDisconnected(reason: String) {
        if (isPlayerVisible) {
            clientSync.applyingRemoteFor(1200)
            clientSync.resetSpeed()
            stopPlayerOverlay(sendStop = false)
        }
        status.text = "Sync: Disconnected ($reason)"
    }

    /** BACK in the player: hide the controls, else stop. A client presses BACK twice to leave the room. */
    private fun handlePlayerBack() {
        // The chat keyboard sits inside the controller: close it properly (restores focus and timeouts).
        closeKeyboardOverlay?.let {
            it()
            return
        }

        if (isControllerVisible()) {
            hideControllerNow()
            playerView.requestFocus()
            return
        }

        if (session.mode == SyncMode.CLIENT) {
            // ✅ Stopping alone bounced straight back: the host's next sync restarts playback.
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastClientBackAtUptime > LEAVE_ROOM_BACK_WINDOW_MS) {
                lastClientBackAtUptime = now
                showMessageAlert("Press BACK again to leave the room")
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
        // A client whose room is gone has nothing left to follow.
        if (session.mode == SyncMode.CLIENT) stopPlaybackBecauseWsDisconnected(reason)
        disconnectSync()
        status.text = "Sync: Disconnected ($reason)"
    }

    override fun onReconnectDue() {
        when (session.mode) {
            SyncMode.NONE -> return
            SyncMode.HOST -> {
                // The server closes a host's room with its socket, so this asks for a new one.
                session.roomKey = null
                session.clientCount = 0
                socket.send(SyncProtocol.helloHost())
            }
            SyncMode.CLIENT -> {
                val key = session.roomKey ?: return
                socket.send(SyncProtocol.helloClient(key))
            }
        }
        updateSyncUi()
    }

    override fun onSocketMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "welcome" -> onWelcome(msg)
            "notify" -> onNotify(msg)
            "peer" -> onPeer(msg)
            "hosts" -> if (session.mode != SyncMode.HOST) onHosts(SyncProtocol.parseHosts(msg))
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
                updateClientsOverlay()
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
                if (wasReconnect) showMessageAlert("Reconnected • new room ${key ?: ""}")
            }
            "client" -> {
                session.mode = SyncMode.CLIENT
                session.roomKey = key
                updateSyncUi()
                clientSync.startStateLoop()
                if (wasReconnect) showMessageAlert("Reconnected to room ${key ?: ""}")
            }
        }
    }

    private fun onNotify(msg: JSONObject) {
        val text = msg.optString("text").ifBlank { msg.optString("message").ifBlank { "(message)" } }
        val from = msg.optJSONObject("from") ?: msg.optJSONObject("by")
        showMessageAlert(text, from?.str("name"))
    }

    private fun onPeer(msg: JSONObject) {
        val event = msg.optString("event")
        val role = msg.optJSONObject("peer")?.optString("role") ?: ""

        if (session.mode == SyncMode.HOST && role == "client") {
            when (event) {
                "join" -> session.clientCount++
                "leave" -> session.clientCount = (session.clientCount - 1).coerceAtLeast(0)
            }
            updateSyncUi()
            return
        }

        if (session.mode == SyncMode.CLIENT && role == "host" && event == "leave") {
            clientForceDisconnect("host disconnected")
        }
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
        val message = msg.optString("message")
        status.text = "Sync error: $code • $message"

        if (code == "STALE_CONTROL") return

        if (session.mode == SyncMode.CLIENT && code in SyncProtocol.CLIENT_ROOM_END_CODES) {
            clientForceDisconnect(code)
            return
        }

        if (code in SyncProtocol.SESSION_REFUSED_CODES) {
            disconnectSync()
            status.text = "Sync error: $code • $message"
        }
    }

    private fun clientForceDisconnect(reason: String) {
        Log.d(SyncProtocol.TAG, "clientForceDisconnect: $reason")
        stopPlaybackBecauseWsDisconnected(reason)
        disconnectSync()
        // After disconnectSync(), which resets the status line.
        status.text = "Sync: Disconnected ($reason)"
    }

    private fun disconnectSync() {
        Log.d(SyncProtocol.TAG, "disconnectSync()")
        hostSync.stop()
        clientSync.reset()
        socket.close()
        session.reset()
        lastClientBackAtUptime = 0L
        updateSyncUi()
    }

    private fun sendRoomMessage(text: String) {
        if (text.isBlank()) return
        socket.send(SyncProtocol.notify(text))
    }

    // ------------------- ClientSyncController.Ui -------------------

    override fun findServer(serverId: String): PlexServer? =
        allServers.firstOrNull { it.clientIdentifier == serverId }

    override val fallbackServer: PlexServer?
        get() = selectedServer ?: allServers.firstOrNull()

    override fun setStatus(text: String) {
        status.text = text
    }

    override fun statusLine(): String = syncStatusLine()

    // ------------------- sync UI -------------------

    private fun syncStatusLine(): String {
        return when (session.mode) {
            SyncMode.NONE -> "Sync: Disconnected"
            SyncMode.HOST -> when {
                socket.isOpen -> {
                    val c = session.clientCount
                    "Sync: HOST • ${session.roomKey ?: "(creating...)"} • $c client${if (c == 1) "" else "s"}"
                }
                socket.isReconnecting -> "Sync: HOST • Reconnecting..."
                else -> "Sync: HOST • Connecting..."
            }
            SyncMode.CLIENT -> when {
                socket.isOpen -> {
                    val key = session.roomKey ?: "(joining...)"
                    val hostHasMedia = session.lastHostState?.let { SyncProtocol.extractRatingKey(it) } != null
                    if (hostHasMedia) "Sync: CLIENT • $key" else "Sync: CLIENT • $key • Waiting for host..."
                }
                socket.isReconnecting -> "Sync: CLIENT • ${session.roomKey ?: ""} • Reconnecting..."
                else -> "Sync: CLIENT • Connecting..."
            }
        }
    }

    private fun updateSyncUi() {
        status.text = syncStatusLine()
        applySyncVisibility()
        updateNowPlayingOverlay()
        updateClientsOverlay()
    }

    private fun applySyncVisibility() {
        val isClientConnected = session.mode == SyncMode.CLIENT && socket.isOpen

        if (isClientConnected) {
            serversList.visibility = View.GONE
            sectionsList.visibility = View.GONE
            alphaBar.visibility = View.GONE
            drawer.closeDrawer(GravityCompat.START)
            drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
        } else {
            serversList.visibility = View.VISIBLE
            sectionsList.visibility = View.VISIBLE
            alphaBar.visibility = View.VISIBLE
            drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
        }

        val inSync = session.mode != SyncMode.NONE
        btnStartHost.visibility = View.VISIBLE
        btnStartHost.text = if (inSync) "DISCONNECT" else "START SYNC HOSTING"

        btnListHosts.visibility = if (inSync) View.GONE else View.VISIBLE
        btnListHosts.isEnabled = !inSync

        if (isClientConnected) btnStartHost.requestFocus()
    }

    // =====================================================================================
    // Host list overlay
    // =====================================================================================

    private fun onHosts(hosts: List<HostRow>) {
        if (drawer.isDrawerOpen(GravityCompat.START)) {
            drawer.closeDrawer(GravityCompat.START)
            drawer.postDelayed({
                showHostsOverlay(hosts)
                swallowDpadFor(250)
            }, 220)
        } else {
            showHostsOverlay(hosts)
            swallowDpadFor(250)
        }
    }

    private fun showHostsOverlay(hosts: List<HostRow>) {
        pickTitle.text = "Hosts"
        pickSubtitle.text = if (hosts.isEmpty()) "No active hosts" else "Select a host to join"

        if (hosts.isEmpty()) {
            pickAdapter.submit(listOf(PickRow("No hosts online", "Start one on another device", onPick = { })))
            showPickOverlay()
            return
        }

        pickAdapter.submit(
            hosts.map { h ->
                val sub = buildString {
                    if (!h.serverName.isNullOrBlank()) append("${h.serverName} • ")
                    append("${h.clientCount} clients")
                    if (!h.mediaTitle.isNullOrBlank()) append(" • ${h.mediaType ?: "media"} • ${h.mediaTitle}")
                    append(if (h.playing) " • Playing" else " • Paused")
                }

                PickRow(
                    title = "${h.hostName} • ${h.key}",
                    sub = sub,
                    onPick = {
                        session.mode = SyncMode.CLIENT
                        session.roomKey = h.key
                        updateSyncUi()
                        socket.send(SyncProtocol.helloClient(h.key))
                        hidePickOverlay()
                    }
                )
            }
        )

        showPickOverlay()
    }

    private fun isOverlayVisible(): Boolean = ::pickOverlay.isInitialized && pickOverlay.visibility == View.VISIBLE

    private fun showPickOverlay() {
        // Remember where focus was so closing can give it back (not on a re-render while open).
        if (pickOverlay.visibility != View.VISIBLE) pickReturnFocus = currentFocus
        setOverlayMode(true)

        pickOverlay.visibility = View.VISIBLE
        pickOverlay.bringToFront()

        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
        if (drawer.isDrawerOpen(GravityCompat.START)) drawer.closeDrawer(GravityCompat.START)

        pickOverlay.requestFocus()
        pickList.post {
            pickList.requestFocus()
            pickList.scrollToPosition(0)
            pickList.post { focusFirstItem(pickList) }
        }
    }

    private fun hidePickOverlay() {
        pickOverlay.visibility = View.GONE
        setOverlayMode(false)

        // ✅ Derive the drawer lock from sync state (a joined client stays locked) instead of always
        // unlocking, and hand focus back so the remote isn't left pointing at nothing.
        applySyncVisibility()

        val back = pickReturnFocus
        pickReturnFocus = null
        grid.post {
            if (isPlayerVisible) return@post
            if (back != null && back.isAttachedToWindow && back.isShown && back.requestFocus()) return@post
            if (lastGridFocusedPos != RecyclerView.NO_POSITION) focusGridPosition(lastGridFocusedPos) else grid.requestFocus()
        }
    }

    private fun setOverlayMode(on: Boolean) {
        findViewById<ViewGroup?>(R.id.mainColumn)?.descendantFocusability =
            if (on) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS

        for (v in listOf<View>(grid, alphaBar, serversList, sectionsList, btnStartHost, btnListHosts)) {
            v.isFocusable = !on
            v.isFocusableInTouchMode = !on
        }
    }

    // =====================================================================================
    // Player overlays: now playing, room, messages, keyboard
    // =====================================================================================

    private fun updateNowPlayingOverlay() {
        val tv = nowPlayingOverlayTv ?: return
        if (!isPlayerVisible) {
            tv.visibility = View.GONE
            tv.text = ""
            return
        }
        tv.visibility = View.VISIBLE
        tv.text = nowPlaying.line()
    }

    private fun updateClientsOverlay() {
        val tv = clientsOverlayTv ?: return

        if (!isPlayerVisible) {
            tv.visibility = View.GONE
            tv.text = ""
            return
        }

        tv.visibility = View.VISIBLE
        if (session.mode == SyncMode.NONE || !socket.isOpen) {
            tv.text = "Room: (not synced)"
            return
        }

        tv.text = buildString {
            append("Room:\n")
            for (p in session.peers.values) {
                append("• ")
                append(if (p.role == "host") "HOST " else "CLIENT ")
                append(p.name)
                append("  ")
                append(fmtMs(p.posMs))
                append(if (p.playing) " ▶" else " ❚❚")
                append("\n")
            }
        }.trimEnd()
    }

    private fun ensureMessageOverlay() {
        if (msgOverlayTv != null) return
        val parent = playerContainer as? ViewGroup ?: return

        val tv = TextView(this).apply {
            visibility = View.GONE
            isFocusable = false
            isFocusableInTouchMode = false
            isClickable = false
            textSize = 14f
            setPadding(18, 12, 18, 12)
            setTextColor(0xFFE7EDF6.toInt())
            setBackgroundColor(0xCC0B1118.toInt()) // dark translucent bg
        }

        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = 24
        }

        parent.addView(tv, lp)
        msgOverlayTv = tv
    }

    private fun showMessageAlert(text: String, fromName: String? = null) {
        ensureMessageOverlay()
        val tv = msgOverlayTv ?: return

        // ✅ The hide is posted on the view itself, not a lifecycle-cancelled job: onStop (e.g. the show
        // picker reopening right after a stop) used to cancel it and leave the message up for good.
        tv.removeCallbacks(hideMessageAlert)
        // A fade still running from the previous message would otherwise hide this one early.
        tv.animate().cancel()

        tv.text = if (!fromName.isNullOrBlank()) "$fromName: $text" else text
        tv.alpha = 1f
        tv.visibility = View.VISIBLE
        tv.bringToFront()

        tv.postDelayed(hideMessageAlert, MESSAGE_VISIBLE_MS)
    }

    private val hideMessageAlert = Runnable {
        val tv = msgOverlayTv ?: return@Runnable
        tv.animate()
            .alpha(0f)
            .setDuration(450)
            .withEndAction {
                tv.visibility = View.GONE
                tv.alpha = 1f
            }
            .start()
    }

    private fun openKeyboardOverlay(onSend: (String) -> Unit) {
        lockControllerVisible()

        val overlay = findViewById<FrameLayout>(R.id.keyboard_overlay)
        val input = findViewById<BackAwareEditText>(R.id.keyboard_text)
        val sendBtn = findViewById<Button>(R.id.keyboard_send)
        val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager

        fun close() {
            closeKeyboardOverlay = null
            restoreControllerBehavior()
            overlay.visibility = View.GONE
            imm.hideSoftInputFromWindow(input.windowToken, 0)
            input.setText("")
            playerView.isFocusable = true
            playerView.isFocusableInTouchMode = true
            playerView.requestFocus()
        }

        fun sendNow() {
            val text = input.text?.toString()?.trim().orEmpty()
            if (text.isNotEmpty()) onSend(text)
            close()
        }

        closeKeyboardOverlay = { close() }

        overlay.visibility = View.VISIBLE
        overlay.bringToFront()
        overlay.elevation = 1000f

        playerView.isFocusable = false
        playerView.isFocusableInTouchMode = false

        input.onImeBack = { close() }
        overlay.setOnClickListener { close() }
        sendBtn.setOnClickListener { sendNow() }

        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendNow()
                true
            } else {
                false
            }
        }

        overlay.isFocusableInTouchMode = true
        overlay.requestFocus()
        overlay.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                close()
                true
            } else {
                false
            }
        }

        input.requestFocus()
        input.post { imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun lockControllerVisible() {
        // Save current settings once
        if (prevControllerTimeoutMs == null) {
            prevControllerTimeoutMs = playerView.controllerShowTimeoutMs
            prevControllerHideOnTouch = playerView.controllerHideOnTouch
        }
        // Keep the controller visible so it doesn't auto-hide and steal focus
        playerView.controllerShowTimeoutMs = 0 // 0 = never auto-hide
        playerView.controllerHideOnTouch = false
        playerView.showController()
    }

    private fun restoreControllerBehavior() {
        prevControllerTimeoutMs?.let { playerView.controllerShowTimeoutMs = it }
        prevControllerHideOnTouch?.let { playerView.controllerHideOnTouch = it }
        prevControllerTimeoutMs = null
        prevControllerHideOnTouch = null
    }

    // =====================================================================================
    // Keys and focus
    // =====================================================================================

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // ✅ BACK is never handled here, only by the OnBackPressedCallback in setupBackHandling():
        // with predictive back (targetSdk 36) the system doesn't deliver KEYCODE_BACK as a key event.
        if (isOverlayVisible()) return super.dispatchKeyEvent(event)

        if (shouldSwallowDpad(event)) return true
        if (!isPlayerVisible) return super.dispatchKeyEvent(event)

        val keyCode = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN

        if (keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
            if (isDown) stopEverythingFromUi()
            return true
        }

        // ✅ Media keys act on the first press. The player applies them and a client's change is sent
        // once, from onPlayWhenReadyChanged. Only D-pad keys are spent on revealing hidden controls.
        if (isDown && isMediaKey(keyCode) && !isControllerVisible()) {
            playerView.showController()
        }
        if (isDown && isDpadKey(keyCode) && !isControllerVisible()) {
            showControlsAndFocus()
            return true
        }

        val handled = super.dispatchKeyEvent(event)
        if (isDown && isDpadKey(keyCode)) {
            playerView.post { ensureControllerKeepsFocus() }
        }
        return handled
    }

    private fun swallowDpadFor(ms: Long) {
        swallowDpadUntilUptime = android.os.SystemClock.uptimeMillis() + ms
    }

    private fun shouldSwallowDpad(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (!isDpadKey(event.keyCode)) return false
        return android.os.SystemClock.uptimeMillis() < swallowDpadUntilUptime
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
            keyCode == KeyEvent.KEYCODE_MEDIA_REWIND

    private fun openSidebar() {
        if (isPlayerVisible) return
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_UNLOCKED, GravityCompat.START)
        drawer.openDrawer(GravityCompat.START)
    }

    private fun closeSidebar() {
        drawer.closeDrawer(GravityCompat.START)
        drawer.setDrawerLockMode(DrawerLayout.LOCK_MODE_LOCKED_CLOSED, GravityCompat.START)
    }

    private fun isControllerVisible(): Boolean =
        playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller)?.visibility == View.VISIBLE

    private fun hideControllerNow() {
        try {
            playerView.hideController()
        } catch (_: Throwable) {
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller)?.visibility = View.GONE
        }
    }

    private fun showControlsAndFocus() {
        playerView.showController()
        playerView.post {
            playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)?.requestFocus()
                ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_progress)?.requestFocus()
        }
    }

    private fun focusPlayerControlsNow() {
        val target = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play_pause)
            ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_play)
            ?: playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_pause)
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
        val controller = playerView.findViewById<View?>(androidx.media3.ui.R.id.exo_controller) ?: return
        if (!isDescendant(currentFocus, controller)) focusPlayerControlsNow()
    }

    private fun isDescendant(child: View?, parent: View): Boolean {
        var v: View? = child
        while (v != null) {
            if (v === parent) return true
            v = v.parent as? View
        }
        return false
    }

    private fun focusRowAt(rv: RecyclerView, pos: Int) {
        rv.post {
            rv.scrollToPosition(pos)
            rv.post {
                rv.findViewHolderForAdapterPosition(pos)?.itemView?.requestFocus() ?: focusFirstItem(rv)
            }
        }
    }

    private fun focusFirstItem(rv: RecyclerView) {
        rv.post {
            val vh0 = rv.findViewHolderForAdapterPosition(0)
            if (vh0 != null) {
                vh0.itemView.requestFocus()
            } else {
                rv.scrollToPosition(0)
                rv.post { rv.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() }
            }
        }
    }

    private fun resetGridToTop() {
        lastGridFocusedPos = 0
        val lm = grid.layoutManager as? GridLayoutManager
        lm?.scrollToPositionWithOffset(0, 0) ?: grid.scrollToPosition(0)
        grid.post {
            grid.findViewHolderForAdapterPosition(0)?.itemView?.requestFocus() ?: grid.requestFocus()
        }
    }

    private fun focusGridPosition(pos: Int) {
        lastGridFocusedPos = pos

        val lm = grid.layoutManager as? GridLayoutManager ?: run {
            grid.scrollToPosition(pos)
            return
        }
        lm.scrollToPositionWithOffset(pos, 0)

        fun tryFocus(attempt: Int) {
            val vh = grid.findViewHolderForAdapterPosition(pos)
            when {
                vh != null -> vh.itemView.requestFocus()
                attempt < 10 -> grid.postOnAnimation { tryFocus(attempt + 1) }
                else -> grid.requestFocus()
            }
        }
        grid.postOnAnimation { tryFocus(0) }
    }

    private fun fmtMs(ms: Long): String {
        var s = (ms / 1000L).coerceAtLeast(0L)
        val h = s / 3600
        s %= 3600
        val m = s / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }
}
