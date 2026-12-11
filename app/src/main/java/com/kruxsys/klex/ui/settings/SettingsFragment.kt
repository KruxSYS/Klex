package com.kruxsys.klex.ui.settings

import com.kruxsys.klex.BuildConfig
import com.kruxsys.klex.sync.SyncUrl
import com.kruxsys.klex.link.LinkService
import android.os.Build
import android.os.Bundle
import android.text.InputFilter
import android.text.format.Formatter
import androidx.lifecycle.lifecycleScope
import com.kruxsys.klex.AppCache
import kotlinx.coroutines.launch
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.DeviceProfile
import com.kruxsys.klex.PlexConnections
import com.kruxsys.klex.Backend
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.R
import com.kruxsys.klex.downloads.DownloadFormat
import com.kruxsys.klex.downloads.KlexDownloads
import com.kruxsys.klex.downloads.StorageLimit
import com.kruxsys.klex.ResumeMode
import com.kruxsys.klex.playback.AudioEffects
import com.kruxsys.klex.playback.NightMode
import com.kruxsys.klex.playback.PictureFit
import com.kruxsys.klex.playback.Qualities
import com.kruxsys.klex.playback.SubtitleSizes
import com.kruxsys.klex.playback.SubtitleStyles
import com.kruxsys.klex.playback.touch.ControlsAutoHide
import com.kruxsys.klex.ui.PanelOption
import com.kruxsys.klex.ui.ServerAwareScreen
import com.kruxsys.klex.ui.SourcesAwareScreen
import com.kruxsys.klex.ui.browseHost
import com.kruxsys.klex.ui.common.CardSizes
import com.kruxsys.klex.ui.common.OptionsAdapter
import java.util.Locale

/** App-wide settings in sections: remote & player, playback, audio & subtitles, watch party, account, about. */
class SettingsFragment : Fragment(), ServerAwareScreen, SourcesAwareScreen {

    private lateinit var adapter: OptionsAdapter

    private enum class Id {
        CARD_SIZE,
        SKIP_BACK, SKIP_FORWARD, CONTROLS_HIDE, PICTURE_FIT, NIGHT_MODE, SCREENSAVER,
        DEFAULT_QUALITY, MOBILE_QUALITY, DIRECT_PLAY, RESUME, AUTO_NEXT, SKIP_INTRO, SKIP_CREDITS,
        AUDIO_LANGUAGE, SUBTITLES_ON, SUBTITLE_LANGUAGE, SUBTITLE_SIZE, SUBTITLE_STYLE, SUBTITLE_COLOR, PASSTHROUGH,
        AUDIO_SYNC, VOLUME_BOOST, VOCAL_BOOST,
        SYNC_SERVER, ROOM_NAME, ROOM_TIMELINE, ROOM_CHAT,
        PLAYBACK_BUFFER,
        DOWNLOAD_LIMIT, DOWNLOAD_UNMETERED, DOWNLOAD_PARALLEL, DOWNLOAD_LOCATION, DOWNLOAD_MANAGE,
        IMAGE_CACHE_SIZE, CLEAR_CACHE,
        SOURCE, ADD_SOURCE, MERGE, PREFERRED, SERVER, SERVER_ENDPOINT, SECURE_ONLY, HOME_USER, SIGN_OUT,
        SEERR, TAUTULLI,
        UPDATE_VERSION, UPDATE_AUTO, UPDATE_CHECK,
        STREAM_INFO, RESET, ABOUT
    }

    /** Space the cache folder uses, worked out in the background ("…" until then). */
    private var cacheSizeText = "…"

    /** The rows as shown; a section header has no id. */
    private var rows: List<Pair<Id?, PanelOption>> = emptyList()

    /** Row index → source id, for the Sources rows ([Id.SOURCE]). */
    private var sourceRows: Map<Int, String> = emptyMap()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val list = view.findViewById<RecyclerView>(R.id.settingsList)
        adapter = OptionsAdapter(emptyList(), ::onPick)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        list.itemAnimator = null
        render()
        refreshCacheSize()
    }

    private fun refreshCacheSize() {
        val context = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            cacheSizeText = Formatter.formatShortFileSize(context, AppCache.sizeBytes(context))
            render()
        }
    }

    private fun render() {
        val p = browseHost.prefs
        val list = mutableListOf<Pair<Id?, PanelOption>>()
        fun header(title: String) = list.add(null to PanelOption(title, header = true))
        fun row(id: Id, label: String, sub: String? = null, checked: Boolean = false) = list.add(id to PanelOption(label, sub, checked))
        val sourceIndex = HashMap<Int, String>()
        val hasPlex = browseHost.hasPlex

        header("Browsing")
        row(Id.CARD_SIZE, "Card size", CardSizes.label(p.cardSize) + " · smaller fits more per row; a library can pick its own next to Genre")

        header("Remote & player")
        row(Id.SKIP_BACK, "Skip back", "${p.skipBackSec} seconds · LEFT while playing, ⏪ and the rewind key")
        row(Id.SKIP_FORWARD, "Skip forward", "${p.skipForwardSec} seconds · RIGHT while playing, ⏩ and the fast-forward key")
        row(Id.CONTROLS_HIDE, "Controls hide after", "${controlsHideInEffect()} seconds")
        row(Id.PICTURE_FIT, "Picture", PictureFit.label(p.pictureFit) + " · also changeable while playing")
        row(Id.NIGHT_MODE, "Night mode", NightMode.label(p.nightDimPercent) + " · darkens the picture, not subtitles · also changeable while playing")
        row(Id.SCREENSAVER, "Allow the screensaver when not playing", "Off keeps the screen on while the app is open", p.allowScreensaver)

        header("Playback")
        row(Id.DEFAULT_QUALITY, "Default quality", Qualities.byId(p.qualityId).label + " · can also be changed while playing")
        // Only a device that can leave Wi-Fi has mobile data to limit.
        if (DeviceProfile.isTouch(requireContext())) {
            row(
                Id.MOBILE_QUALITY, "Mobile data quality",
                if (p.limitOnMobile) {
                    Qualities.byId(p.mobileQualityId).label + " · a ceiling off Wi-Fi; a lower choice is left alone"
                } else {
                    "Unlimited · the default quality is used on mobile data too"
                }
            )
        }
        row(Id.DIRECT_PLAY, "Allow direct play", "Play the file itself when this device can (Original / Auto quality)", p.allowDirectPlay)
        row(Id.RESUME, "Partly watched titles", RESUME_MODES.firstOrNull { it.first == p.resumeMode }?.second ?: RESUME_MODES.first().second)
        row(Id.AUTO_NEXT, "Play next episode automatically", "When an episode ends (host or on your own)", p.autoPlayNext)
        row(Id.SKIP_INTRO, "Skip intros automatically", "When Plex has intro markers", p.autoSkipIntro)
        row(Id.SKIP_CREDITS, "Skip credits automatically", "Rolls on to the next episode when enabled above", p.autoSkipCredits)
        row(
            Id.PLAYBACK_BUFFER, "Playback buffer",
            (if (p.largePlaybackBuffer) "Large · up to 60 s ahead, keeps 15 s for skipping back" else "Standard · up to 20 s ahead") +
                    " · applies from the next video"
        )

        header("Audio & subtitles")
        row(Id.AUDIO_LANGUAGE, "Preferred audio language", (p.audioLanguage?.let(::languageLabel) ?: "Any") + " · also remembered when you pick audio")
        row(Id.SUBTITLES_ON, "Subtitles on by default", "In the preferred subtitle language when the file has it", p.subtitlesOn)
        row(Id.SUBTITLE_LANGUAGE, "Preferred subtitle language", p.subtitleLanguage?.let(::languageLabel) ?: "Any")
        row(Id.SUBTITLE_SIZE, "Subtitle size", SubtitleSizes.LABELS[p.subtitleSize.coerceIn(0, SubtitleSizes.LABELS.lastIndex)])
        row(Id.SUBTITLE_STYLE, "Subtitle style", SubtitleStyles.label(p.subtitleStyle) + " · not for subtitles Plex burns into the picture")
        if (p.subtitleStyle > 0) row(Id.SUBTITLE_COLOR, "Subtitle colour", SubtitleStyles.colorLabel(p.subtitleColor))
        row(
            Id.PASSTHROUGH, "Audio passthrough",
            "Dolby/DTS sent untouched to a receiver. Volume can't be changed on this device while it plays",
            p.audioPassthrough
        )

        row(Id.AUDIO_SYNC, "Audio sync", AudioEffects.delayLabel(p.defaultAudioDelayMs) + " · default for every title; one set in the player wins")
        row(Id.VOLUME_BOOST, "Volume boost", AudioEffects.volumeLabel(p.volumeBoostDb) + " · also changeable while playing")
        row(Id.VOCAL_BOOST, "Vocal boost", AudioEffects.VOCAL_LABELS[p.vocalBoost.coerceIn(0, 3)] + " · also changeable while playing")

        header("Watch party")
        row(
            Id.SYNC_SERVER, "Sync server",
            p.syncServerUrl.ifBlank { null }?.let { "$it · the server rooms are hosted on" } ?: "None set · needed to host or join rooms"
        )
        row(Id.ROOM_NAME, "Name shown in rooms", (p.roomName ?: "${Build.MODEL} (device name)") + " · used when you next host or join")
        row(
            Id.ROOM_TIMELINE, "Show the room on the timeline",
            "With the controls up: everyone's position as markers (host white, others lavender) and their times",
            p.showRoomTimeline
        )
        row(Id.ROOM_CHAT, "Show room messages over the video", "Chat still appears in the room panel when off", p.showRoomChat)

        // Downloads are a Plex feature: only with a Plex source (Plex downloads stay on the device otherwise).
        if (hasPlex) {
            header("Downloads")
            row(Id.DOWNLOAD_LIMIT, "Storage limit", StorageLimit.label(p.downloadLimitGb) + " · new downloads that would go over it are refused")
            row(Id.DOWNLOAD_UNMETERED, "Download on Wi-Fi or Ethernet only", "Off also downloads on mobile data", p.downloadUnmeteredOnly)
            row(Id.DOWNLOAD_PARALLEL, "Parallel downloads", "${p.downloadParallel} at a time")
            row(Id.DOWNLOAD_LOCATION, "Storage location", downloadLocation())
            row(Id.DOWNLOAD_MANAGE, "Manage downloads", "Space used, statistics, and deleting downloads")
        }

        header("Storage")
        row(Id.IMAGE_CACHE_SIZE, "Image cache size", "${p.imageCacheMb} MB · for artwork saved on this device; applies the next time the app opens")
        row(Id.CLEAR_CACHE, "Clear cache", "Saved artwork and temporary files · $cacheSizeText · keeps downloads")

        header("Sources")
        val states = browseHost.sourceStates
        for (st in states) {
            val status = when {
                st.loading -> "Connecting…"
                st.error != null -> "Can't reach it · OK to retry"
                else -> "${st.sections.size} ${if (st.sections.size == 1) "library" else "libraries"}"
            }
            val who = if (st.source.isPlex) (p.homeUserTitle ?: "Plex account") else st.source.userName?.let { "signed in as $it" }
            val where = if (st.source.isPlex) st.server?.name else st.source.url
            sourceIndex[list.size] = st.source.id
            list.add(Id.SOURCE to PanelOption(st.source.label, listOfNotNull(who, where, status).joinToString(" · ")))
        }
        row(Id.ADD_SOURCE, "Add a source", "Plex, Jellyfin or Emby · their libraries show together")
        if (states.size >= 2) {
            row(
                Id.MERGE, "Merge libraries",
                if (p.mergeLibraries) "One Movies and one TV Shows for every source; a title on several shows once"
                else "Off · each source's libraries listed under its name",
                p.mergeLibraries
            )
            row(Id.PREFERRED, "Preferred source", preferredLabel() + " · plays when a title is on several")
        }
        row(Id.SIGN_OUT, "Sign out of everything", "Every source · back to Add a server")

        if (hasPlex) {
            header("Plex")
            row(Id.SERVER, "Plex server", browseHost.servers.firstOrNull { it.isPlex && it.clientIdentifier == browseHost.prefs.lastServerId }?.name ?: "Not connected")
            row(Id.SERVER_ENDPOINT, "Server connection", endpointSummary())
            row(
                Id.SECURE_ONLY, "Secure connections only",
                if (p.secureConnectionsOnly) "Only https to Plex servers · your Plex token never travels unencrypted"
                else "Off · plain http is used when no https connection answers",
                p.secureConnectionsOnly
            )
            row(Id.HOME_USER, "Plex user", (p.homeUserTitle ?: "Account owner") + " · switch between your Plex Home's users")
        }

        header("Connected services")
        row(Id.SEERR, "Seerr", browseHost.seerr.linkedAs?.let { "Linked as $it" } ?: "Not linked · Discover and requests need your Seerr (Overseerr / Jellyseerr)")
        // Activity (Tautulli) watches a Plex server: only with a Plex source.
        if (hasPlex) {
            row(Id.TAUTULLI, "Tautulli", browseHost.tautulli.linkedAs?.let { "Linked as $it" } ?: "Not linked · Activity needs your Tautulli")
        }

        header(getString(R.string.update_section))
        val updates = browseHost.updates
        row(Id.UPDATE_VERSION, getString(R.string.update_version_label), getString(R.string.update_version_value, appVersion(), appVersionCode()))
        if (updates.enabled) {
            row(Id.UPDATE_AUTO, getString(R.string.update_auto_label), getString(R.string.update_auto_sub), p.autoUpdateCheck)
            row(Id.UPDATE_CHECK, getString(R.string.update_check_label), updates.lastStatus ?: lastCheckedText())
        } else {
            row(Id.UPDATE_CHECK, getString(R.string.update_off_label), getString(R.string.update_off_sub))
        }

        header("About & troubleshooting")
        row(Id.STREAM_INFO, "Show stream info with the controls", "Direct play or transcode, resolution, codecs, dropped frames", p.showStreamInfo)
        row(Id.RESET, "Reset settings", "Back to the defaults, including audio sync saved per title. Keeps you signed in")
        row(Id.ABOUT, getString(R.string.app_name) + " by KruxSYS", "Version ${appVersion()} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")

        rows = list
        sourceRows = sourceIndex
        // In place, so the row that was just toggled keeps focus.
        adapter.update(rows.map { it.second })
    }

    private fun onPick(index: Int) {
        val id = rows.getOrNull(index)?.first ?: return
        val p = browseHost.prefs
        when (id) {
            Id.CARD_SIZE -> return pick("Card size", CardSizes.LABELS, p.cardSize) { p.cardSize = it }
            Id.SKIP_BACK -> return pickSeconds("Skip back", SKIP_BACK_STEPS, p.skipBackSec) { p.skipBackSec = it }
            Id.SKIP_FORWARD -> return pickSeconds("Skip forward", SKIP_FORWARD_STEPS, p.skipForwardSec) { p.skipForwardSec = it }
            Id.CONTROLS_HIDE -> return pickSeconds("Controls hide after", CONTROLS_HIDE_STEPS, controlsHideInEffect()) { p.controlsHideSec = it }
            Id.PICTURE_FIT -> return pick("Picture", PictureFit.LABELS, p.pictureFit, PictureFit.NOTES) { p.pictureFit = it }
            Id.NIGHT_MODE -> return pick(
                "Night mode",
                NightMode.STEPS.map(NightMode::label),
                NightMode.STEPS.indexOf(p.nightDimPercent)
            ) { p.nightDimPercent = NightMode.STEPS[it] }
            Id.SCREENSAVER -> p.allowScreensaver = !p.allowScreensaver

            Id.DEFAULT_QUALITY -> return pickQuality(advanced = false)
            Id.MOBILE_QUALITY -> return pickMobileQuality()
            Id.DIRECT_PLAY -> p.allowDirectPlay = !p.allowDirectPlay
            Id.RESUME -> return pick(
                "Partly watched titles",
                RESUME_MODES.map { it.second },
                RESUME_MODES.indexOfFirst { it.first == p.resumeMode },
                RESUME_MODES.map { it.third }
            ) { p.resumeMode = RESUME_MODES[it].first }
            Id.AUTO_NEXT -> p.autoPlayNext = !p.autoPlayNext
            Id.SKIP_INTRO -> p.autoSkipIntro = !p.autoSkipIntro
            Id.SKIP_CREDITS -> p.autoSkipCredits = !p.autoSkipCredits

            Id.AUDIO_LANGUAGE -> return pickLanguage("Preferred audio language", p.audioLanguage) { p.audioLanguage = it }
            Id.SUBTITLES_ON -> p.subtitlesOn = !p.subtitlesOn
            Id.SUBTITLE_LANGUAGE -> return pickLanguage("Preferred subtitle language", p.subtitleLanguage) { p.subtitleLanguage = it }
            Id.SUBTITLE_SIZE -> return pick("Subtitle size", SubtitleSizes.LABELS, p.subtitleSize) { p.subtitleSize = it }
            Id.SUBTITLE_STYLE -> return pick("Subtitle style", SubtitleStyles.LABELS, p.subtitleStyle, SubtitleStyles.NOTES) { p.subtitleStyle = it }
            Id.SUBTITLE_COLOR -> return pick("Subtitle colour", SubtitleStyles.COLOR_LABELS, p.subtitleColor) { p.subtitleColor = it }
            Id.PASSTHROUGH -> p.audioPassthrough = !p.audioPassthrough
            Id.AUDIO_SYNC -> return pick(
                "Audio sync (default)",
                AudioEffects.DELAY_STEPS_MS.map(AudioEffects::delayLabel),
                AudioEffects.DELAY_STEPS_MS.indexOf(p.defaultAudioDelayMs),
                AudioEffects.DELAY_STEPS_MS.map { ms -> if (ms > 0) "Sound later" else if (ms < 0) "Sound earlier" else "As in the file" }
            ) { p.defaultAudioDelayMs = AudioEffects.DELAY_STEPS_MS[it] }
            Id.VOLUME_BOOST -> return pick(
                "Volume boost",
                AudioEffects.VOLUME_STEPS_DB.map(AudioEffects::volumeLabel),
                AudioEffects.VOLUME_STEPS_DB.indexOf(p.volumeBoostDb)
            ) { p.volumeBoostDb = AudioEffects.VOLUME_STEPS_DB[it] }
            Id.VOCAL_BOOST -> return pick("Vocal boost", AudioEffects.VOCAL_LABELS, p.vocalBoost, AudioEffects.VOCAL_NOTES) { p.vocalBoost = it }

            Id.PLAYBACK_BUFFER -> return pick(
                "Playback buffer",
                listOf("Standard", "Large"),
                if (p.largePlaybackBuffer) 1 else 0,
                listOf("Up to 20 s ahead · lightest on memory", "Up to 60 s ahead and 15 s back · for 4K over Wi-Fi; limited by this device's memory")
            ) { p.largePlaybackBuffer = it == 1 }
            Id.IMAGE_CACHE_SIZE -> return pick(
                "Image cache size",
                IMAGE_CACHE_STEPS_MB.map { if (it >= 1000) "${it / 1000} GB" else "$it MB" },
                IMAGE_CACHE_STEPS_MB.indexOf(p.imageCacheMb),
                listOf("A few thousand posters", "Recommended", "Room for more backdrops", "Needs plenty of free space")
            ) { p.imageCacheMb = IMAGE_CACHE_STEPS_MB[it] }
            Id.CLEAR_CACHE -> {
                browseHost.showOptions(
                    "Clear cache?",
                    listOf(
                        PanelOption("Clear", "Frees $cacheSizeText. Artwork downloads again as you browse. Keeps sign-in and settings"),
                        PanelOption("Cancel")
                    )
                ) { i ->
                    if (i != 0 || view == null) return@showOptions
                    val context = requireContext().applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        AppCache.clear(context)
                        browseHost.showMessage("Cache cleared")
                        if (view != null) refreshCacheSize()
                    }
                }
                return
            }
            Id.DOWNLOAD_LIMIT -> return pick(
                "Download storage limit",
                StorageLimit.OPTIONS_GB.map(StorageLimit::label),
                StorageLimit.OPTIONS_GB.indexOf(p.downloadLimitGb).coerceAtLeast(0)
            ) { p.downloadLimitGb = StorageLimit.OPTIONS_GB[it] }
            Id.DOWNLOAD_UNMETERED -> p.downloadUnmeteredOnly = !p.downloadUnmeteredOnly
            Id.DOWNLOAD_PARALLEL -> return pick(
                "Parallel downloads",
                listOf("1 at a time", "2 at a time", "3 at a time"),
                p.downloadParallel - 1,
                listOf("Each title finishes sooner", null, "Can slow playback on the same network")
            ) { p.downloadParallel = it + 1 }
            Id.DOWNLOAD_LOCATION -> return
            Id.DOWNLOAD_MANAGE -> return browseHost.openDownloads()
            Id.ROOM_NAME -> return editRoomName()
            Id.SYNC_SERVER -> return editSyncServer()
            Id.SEERR -> return manageLink(LinkService.SEERR, "Seerr", browseHost.seerr.isLinked) {
                browseHost.seerr.unlink()
            }
            Id.TAUTULLI -> return manageLink(LinkService.TAUTULLI, "Tautulli", browseHost.tautulli.isLinked) {
                browseHost.tautulli.unlink()
            }
            Id.UPDATE_VERSION -> return
            Id.UPDATE_AUTO -> p.autoUpdateCheck = !p.autoUpdateCheck
            Id.UPDATE_CHECK -> {
                // Always a fresh check; the result lands on this row (and the offer, when there is one).
                browseHost.updates.checkNow { if (view != null) render() }
                return
            }
            Id.ROOM_TIMELINE -> p.showRoomTimeline = !p.showRoomTimeline
            Id.ROOM_CHAT -> p.showRoomChat = !p.showRoomChat

            Id.SOURCE -> return sourceActions(sourceRows[index] ?: return)
            Id.ADD_SOURCE -> {
                browseHost.showOptions("Add a source", listOf(
                    PanelOption("Plex", if (browseHost.hasPlex) "Signed in already · your Plex servers are in the menu" else "Sign in with a code or QR"),
                    PanelOption("Jellyfin", "Server address, then Quick Connect or a password"),
                    PanelOption("Emby", "Server address, then your user name and password")
                )) { i ->
                    when (i) {
                        0 -> if (!browseHost.hasPlex) browseHost.addSource(Backend.PLEX)
                        1 -> browseHost.addSource(Backend.JELLYFIN)
                        2 -> browseHost.addSource(Backend.EMBY)
                    }
                }
                return
            }
            Id.MERGE -> {
                p.mergeLibraries = !p.mergeLibraries
                browseHost.settingsChanged()
                render()
                return
            }
            Id.PREFERRED -> {
                val states = browseHost.sourceStates
                val current = p.preferredSources.firstOrNull()
                browseHost.showOptions(
                    "Preferred source",
                    listOf(PanelOption("Best quality", "The copy with the highest resolution, HDR and audio", checked = current == null)) +
                            states.map { PanelOption(it.source.label, "First when a title is on several", checked = it.source.id == current) }
                ) { i ->
                    p.preferredSources = if (i == 0) emptyList() else listOf(states[i - 1].source.id)
                    browseHost.settingsChanged()
                    if (view != null) render()
                }
                return
            }
            Id.SERVER -> {
                val servers = browseHost.servers.filter { it.isPlex }
                browseHost.showOptions(
                    "Plex server",
                    servers.map { PanelOption(it.name, checked = it.clientIdentifier == browseHost.prefs.lastServerId) }
                ) { i -> browseHost.switchServer(servers[i]) }
                return
            }
            Id.SERVER_ENDPOINT -> return pickEndpoint()
            Id.SECURE_ONLY -> {
                if (p.secureConnectionsOnly) {
                    browseHost.showOptions(
                        "Allow unencrypted connections?",
                        listOf(
                            PanelOption("Allow http", "Only when no https one answers · readable on the network"),
                            PanelOption("Cancel", "Keep secure connections only")
                        )
                    ) { i ->
                        if (i != 0) return@showOptions
                        browseHost.prefs.secureConnectionsOnly = false
                        browseHost.settingsChanged()
                        if (view != null) render()
                    }
                    return
                }
                p.secureConnectionsOnly = true
            }
            Id.HOME_USER -> {
                browseHost.showUserPicker()
                return
            }
            Id.SIGN_OUT -> {
                browseHost.showOptions(
                    "Sign out of every source?",
                    listOf(PanelOption("Sign out", "Downloads stay on this device"), PanelOption("Cancel"))
                ) { i ->
                    if (i == 0) browseHost.signOut()
                }
                return
            }

            Id.STREAM_INFO -> p.showStreamInfo = !p.showStreamInfo
            Id.RESET -> {
                browseHost.showOptions(
                    "Reset settings?",
                    listOf(PanelOption("Reset", "Keeps you signed in and on this server"), PanelOption("Cancel"))
                ) { i ->
                    if (i != 0) return@showOptions
                    browseHost.prefs.resetViewerSettings()
                    browseHost.settingsChanged()
                    browseHost.showMessage("Settings reset")
                    if (view != null) render()
                }
                return
            }
            Id.ABOUT -> return
        }
        browseHost.settingsChanged()
        render()
    }

    /** The server whose connection Settings › Server connection shows: the one in use, else the one being opened. */
    private fun endpointServer(): PlexServer? =
        browseHost.server ?: browseHost.servers.firstOrNull { it.clientIdentifier == browseHost.prefs.lastServerId }

    private fun endpointSummary(): String {
        val server = endpointServer() ?: return "Not connected"
        val policy = browseHost.prefs.connectionPolicy()
        val inUse = PlexConnections.find(server.connections, server.baseUrl)?.let { c ->
            PlexConnections.label(c) + if (c.secure) "" else " (http, not encrypted)"
        }
        val pin = PlexConnections.activePin(server.clientIdentifier, server.connections, policy)
        return when {
            pin != null -> "${PlexConnections.label(pin)} · chosen for ${server.name}"
            policy.pins.containsKey(server.clientIdentifier) -> "Automatic · the chosen connection isn't available now" +
                    (inUse?.let { " · using $it" } ?: "")
            else -> "Automatic" + (inUse?.let { " · using $it" } ?: "") + " · the fastest that answers"
        }
    }

    /** Automatic, or one of the server's connections (plain http ones only with Secure connections only off). */
    private fun pickEndpoint() {
        val server = endpointServer() ?: return browseHost.showMessage("Connect to a Plex server first")
        val p = browseHost.prefs
        val policy = p.connectionPolicy()
        val shown = PlexConnections.allowed(server.connections, policy.secureOnly)
        if (shown.isEmpty()) return browseHost.showMessage("Plex lists no connections for ${server.name}")
        val pin = PlexConnections.activePin(server.clientIdentifier, server.connections, policy)
        val hidden = server.connections.distinctBy { it.uri }.size - shown.size
        val options = buildList {
            // One line: the hidden-http note replaces the preference note.
            val note = if (hidden > 0) "Fastest secure one that answers · $hidden http not shown" else "Fastest that answers · secure and direct first"
            add(PanelOption("Automatic", note, checked = pin == null))
            shown.forEach { c ->
                val note = if (c.uri.equals(server.baseUrl, ignoreCase = true)) " · in use" else ""
                add(PanelOption(PlexConnections.label(c), PlexConnections.detail(c) + note, checked = c == pin))
            }
        }
        browseHost.showOptions("Connection to ${server.name}", options) { i ->
            if (i > shown.size) return@showOptions
            val uri = if (i == 0) null else shown[i - 1].uri
            p.setServerEndpoint(server.clientIdentifier, uri)
            browseHost.settingsChanged()
            if (view != null) render()
        }
    }

    /** Where downloads are kept (read-only) and the space left there. */
    private fun downloadLocation(): String {
        val engine = KlexDownloads.peek()
        val path = engine?.root?.path ?: browseHost.prefs.downloadRoot ?: return "Chosen at the first download · app storage, removed on uninstall"
        val free = engine?.let { " · ${DownloadFormat.size(it.freeBytes())} free" }.orEmpty()
        return path + free
    }

    private fun pick(title: String, labels: List<String>, current: Int, notes: List<String?> = emptyList(), save: (Int) -> Unit) {
        val options = labels.mapIndexed { i, label -> PanelOption(label, notes.getOrNull(i), checked = i == current) }
        browseHost.showOptions(title, options) { i ->
            save(i)
            browseHost.settingsChanged()
            if (view != null) render()
        }
    }

    private fun pickSeconds(title: String, steps: List<Int>, current: Int, save: (Int) -> Unit) =
        pick(title, steps.map { "$it seconds" }, steps.indexOf(current)) { save(steps[it]) }

    /** The same tiers as the player's Quality list, with the full grid behind "More qualities…". */
    private fun pickQuality(advanced: Boolean) {
        val p = browseHost.prefs
        val list = if (advanced) Qualities.presets else Qualities.tiers
        val options = list.map { PanelOption(it.label, Qualities.noteFor(it, qualityProduct()), checked = it.id == p.qualityId) } +
                if (advanced) emptyList() else listOf(PanelOption("More qualities…", "Exact resolution and bitrate"))
        browseHost.showOptions(if (advanced) "More qualities" else "Default quality", options) { i ->
            val quality = list.getOrNull(i) ?: return@showOptions pickQuality(advanced = true)
            p.qualityId = quality.id
            if (view != null) render()
        }
    }

    /** The mobile ceiling: the same tiers, plus turning the cap off entirely. */
    private fun pickMobileQuality() {
        val p = browseHost.prefs
        // Original and Auto carry no limit at all, so they can't act as a ceiling.
        val list = Qualities.tiers.filterNot { Qualities.allowsDirectPlay(it) }
        val options = list.map { PanelOption(it.label, Qualities.noteFor(it, qualityProduct()), checked = p.limitOnMobile && it.id == p.mobileQualityId) } +
                PanelOption("Unlimited", "Use the default quality on mobile data too", checked = !p.limitOnMobile)
        browseHost.showOptions("Mobile data quality", options) { i ->
            if (i == list.size) {
                p.limitOnMobile = false
            } else {
                p.limitOnMobile = true
                p.mobileQualityId = list[i].id
            }
            if (view != null) render()
        }
    }

    /** "Any" (the file's default track), the current choice if it isn't common, then common languages. */
    private fun pickLanguage(title: String, current: String?, save: (String?) -> Unit) {
        val codes = listOfNotNull(current?.takeIf { c -> LANGUAGES.none { it.equals(c, ignoreCase = true) } }) + LANGUAGES
        val labels = listOf("Any") + codes.map(::languageLabel)
        val checked = if (current == null) 0 else 1 + codes.indexOfFirst { it.equals(current, ignoreCase = true) }
        pick(title, labels, checked, listOf("Use what the file marks as default")) { i -> save(if (i == 0) null else codes[i - 1]) }
    }

    /** "eng" -> "English"; anything that isn't a language code (Plex sometimes stores the name) as it is. */
    private fun languageLabel(code: String): String {
        if (code.length !in 2..3) return code
        val name = Locale.forLanguageTag(code).getDisplayLanguage(Locale.getDefault())
        return name.takeIf { it.isNotBlank() && !it.equals(code, ignoreCase = true) } ?: code
    }

    /**
     * A connected service's row: not linked opens the link screen; linked offers Relink / Unlink (C11).
     * Unlink clears the URL, key and session.
     */
    private fun manageLink(service: LinkService, name: String, linked: Boolean, unlink: () -> Unit) {
        if (!linked) {
            browseHost.openLink(service)
            return
        }
        browseHost.showOptions(name, listOf(PanelOption("Relink", "Change the address or how to sign in"), PanelOption("Unlink", "Forget the address, key and session"))) { which ->
            when (which) {
                0 -> browseHost.openLink(service)
                1 -> {
                    unlink()
                    browseHost.showMessage("$name unlinked")
                    browseHost.settingsChanged()
                    if (view != null) render()
                }
            }
        }
    }

    /** Back from the link screen (pushed over Settings): the service rows may have changed. */
    /** A reconnect (e.g. after a connection setting) finished: the server and connection rows follow it. */
    /** A source loaded, failed or came back: the Sources rows follow. */
    override fun onSourcesChanged() {
        if (view != null) render()
    }

    /** Retry / Move up / Move down / Sign out for one source. */
    private fun sourceActions(id: String) {
        val st = browseHost.sourceStates.firstOrNull { it.source.id == id } ?: return
        val all = browseHost.sourceStates
        val i = all.indexOf(st)
        val actions = buildList<Pair<PanelOption, () -> Unit>> {
            if (!st.ready) add(PanelOption("Retry", st.error ?: "Connecting…") to { browseHost.retrySource(id) })
            if (i > 0) add(PanelOption("Move up", "Earlier in the menu") to { browseHost.prefs.moveSource(id, -1); browseHost.showMessage("Applies the next time Klex starts") })
            if (i < all.lastIndex) add(PanelOption("Move down", "Later in the menu") to { browseHost.prefs.moveSource(id, 1); browseHost.showMessage("Applies the next time Klex starts") })
            add(PanelOption("Sign out of ${st.source.label}", "The other sources stay signed in") to { browseHost.signOutSource(id) })
        }
        browseHost.showOptions(st.source.label, actions.map { it.first }) { k -> actions.getOrNull(k)?.second?.invoke() }
    }

    private fun preferredLabel(): String {
        val id = browseHost.prefs.preferredSources.firstOrNull() ?: return "Best quality"
        return browseHost.sourceStates.firstOrNull { it.source.id == id }?.source?.label ?: "Best quality"
    }

    /** Who "decides" for Auto quality: the one kind of server signed in, else the server playing. */
    private fun qualityProduct(): String? =
        browseHost.sourceStates.map { it.source.kindLabel }.distinct().singleOrNull()

    override fun onServerChanged() {
        if (view != null) render()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && view != null) render()
    }

    /** Settings › Watch party › Sync server: a ws:// or wss:// address (F21). */
    private fun editSyncServer() {
        val context = requireContext()
        val p = browseHost.prefs
        val input = EditText(context).apply {
            setText(p.syncServerUrl)
            hint = "wss://sync.example.com"
            isSingleLine = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val frame = FrameLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        roomNameDialog?.dismiss()
        roomNameDialog = AlertDialog.Builder(context)
            .setTitle("Sync server")
            .setMessage("The watch-party server rooms are hosted on. Changing it leaves the room you're in.")
            .setView(frame)
            .setPositiveButton("Save") { _, _ ->
                val url = SyncUrl.normalise(input.text.toString())
                if (url == null) {
                    browseHost.showMessage("That isn't a ws:// or wss:// address")
                    return@setPositiveButton
                }
                p.syncServerUrl = url
                browseHost.settingsChanged()
                if (view != null) render()
            }
            .apply {
                if (BuildConfig.SYNC_SERVER_URL.isNotBlank()) setNeutralButton("Use default") { _, _ ->
                    p.resetSyncServerUrl()
                    browseHost.settingsChanged()
                    if (view != null) render()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    private fun editRoomName() {
        val context = requireContext()
        val input = EditText(context).apply {
            setText(browseHost.prefs.roomName.orEmpty())
            hint = Build.MODEL
            isSingleLine = true
            filters = arrayOf(InputFilter.LengthFilter(32))
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelection(text.length)
        }
        val pad = (20 * resources.displayMetrics.density).toInt()
        val frame = FrameLayout(context).apply {
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        roomNameDialog?.dismiss()
        roomNameDialog = AlertDialog.Builder(context)
            .setTitle("Name shown in rooms")
            .setView(frame)
            .setPositiveButton("Save") { _, _ ->
                browseHost.prefs.roomName = input.text.toString().trim().ifBlank { null }
                if (view != null) render()
            }
            .setNeutralButton("Use device name") { _, _ ->
                browseHost.prefs.roomName = null
                if (view != null) render()
            }
            .setNegativeButton("Cancel", null)
            .show()
        input.requestFocus()
    }

    /** The room-name dialog, dismissed with the view (it outlived it, leaking its window). */
    private var roomNameDialog: AlertDialog? = null

    override fun onDestroyView() {
        roomNameDialog?.dismiss()
        roomNameDialog = null
        super.onDestroyView()
    }

    /**
     * The hide delay actually used: touch defaults to 3 s when nothing was chosen. ✅ TV still reads
     * controlsHideSec (default 5), so its row is unchanged.
     */
    private fun controlsHideInEffect(): Int {
        val p = browseHost.prefs
        if (!DeviceProfile.isTouch(requireContext())) return p.controlsHideSec
        return (ControlsAutoHide.timeoutMs(isTouch = true, storedSec = p.controlsHideSecOrNull) / 1000L).toInt()
    }

    private fun appVersionCode(): Long =
        runCatching { requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).longVersionCode }
            .getOrDefault(0L)

    /** "Last checked 4 Dec 2026, 10:12", or what the button does when it never ran. */
    private fun lastCheckedText(): String {
        val last = browseHost.prefs.lastUpdateCheckMs
        if (last <= 0) return getString(R.string.update_check_never)
        val text = android.text.format.DateUtils.formatDateTime(
            requireContext(), last,
            android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_MONTH
        )
        return getString(R.string.update_check_last, text)
    }

    @Suppress("DEPRECATION") // getPackageInfo(String, Int) is fine for reading our own version name
    private fun appVersion(): String =
        runCatching { requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName }
            .getOrNull() ?: "?"

    private companion object {
        val SKIP_BACK_STEPS = listOf(5, 10, 15, 30, 60)
        val SKIP_FORWARD_STEPS = listOf(10, 15, 30, 60, 90, 120)
        val CONTROLS_HIDE_STEPS = listOf(3, 5, 8, 15)
        val IMAGE_CACHE_STEPS_MB = listOf(100, 250, 500, 1000)

        val RESUME_MODES = listOf(
            Triple(ResumeMode.DEFAULT, "Resume, ask on episodes", "Continue Watching resumes; picking a partly watched episode asks"),
            Triple(ResumeMode.ASK, "Always ask", "Resume or play from the start"),
            Triple(ResumeMode.RESUME, "Always resume", null),
            Triple(ResumeMode.START, "Always start over", null)
        )

        /** Plex language codes (ISO 639-2), as the app remembers them from picked tracks. */
        val LANGUAGES = listOf(
            "eng", "spa", "fra", "deu", "ita", "por", "nld", "swe", "nor", "dan", "fin",
            "pol", "rus", "tur", "ara", "hin", "jpn", "kor", "zho"
        )
    }
}
