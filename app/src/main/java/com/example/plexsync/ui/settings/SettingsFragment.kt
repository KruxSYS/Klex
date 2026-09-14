package com.example.plexsync.ui.settings

import android.os.Build
import android.os.Bundle
import android.text.InputFilter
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
import com.example.plexsync.R
import com.example.plexsync.ResumeMode
import com.example.plexsync.playback.Qualities
import com.example.plexsync.playback.SubtitleSizes
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.OptionsAdapter
import java.util.Locale

/** App-wide settings in sections: remote & player, playback, audio & subtitles, watch party, account, about. */
class SettingsFragment : Fragment() {

    private lateinit var adapter: OptionsAdapter

    private enum class Id {
        SKIP_BACK, SKIP_FORWARD, CONTROLS_HIDE, SCREENSAVER,
        DEFAULT_QUALITY, DIRECT_PLAY, RESUME, AUTO_NEXT, SKIP_INTRO, SKIP_CREDITS,
        AUDIO_LANGUAGE, SUBTITLES_ON, SUBTITLE_LANGUAGE, SUBTITLE_SIZE, PASSTHROUGH,
        ROOM_NAME, ROOM_CHAT,
        SERVER, SIGN_OUT,
        STREAM_INFO, RESET, ABOUT
    }

    /** The rows as shown; a section header has no id. */
    private var rows: List<Pair<Id?, PanelOption>> = emptyList()

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val list = view.findViewById<RecyclerView>(R.id.settingsList)
        adapter = OptionsAdapter(emptyList(), ::onPick)
        list.layoutManager = LinearLayoutManager(requireContext())
        list.adapter = adapter
        list.itemAnimator = null
        render()
    }

    private fun render() {
        val p = browseHost.prefs
        val list = mutableListOf<Pair<Id?, PanelOption>>()
        fun header(title: String) = list.add(null to PanelOption(title, header = true))
        fun row(id: Id, label: String, sub: String? = null, checked: Boolean = false) = list.add(id to PanelOption(label, sub, checked))

        header("Remote & player")
        row(Id.SKIP_BACK, "Skip back", "${p.skipBackSec} seconds · LEFT while playing, ⏪ and the rewind key")
        row(Id.SKIP_FORWARD, "Skip forward", "${p.skipForwardSec} seconds · RIGHT while playing, ⏩ and the fast-forward key")
        row(Id.CONTROLS_HIDE, "Controls hide after", "${p.controlsHideSec} seconds")
        row(Id.SCREENSAVER, "Allow the screensaver when not playing", "Off keeps the screen on while the app is open", p.allowScreensaver)

        header("Playback")
        row(Id.DEFAULT_QUALITY, "Default quality", Qualities.byId(p.qualityId).label + " · can also be changed while playing")
        row(Id.DIRECT_PLAY, "Allow direct play", "Play the file itself when this device can (Original / Auto quality)", p.allowDirectPlay)
        row(Id.RESUME, "Partly watched titles", RESUME_MODES.firstOrNull { it.first == p.resumeMode }?.second ?: RESUME_MODES.first().second)
        row(Id.AUTO_NEXT, "Play next episode automatically", "When an episode ends (host or on your own)", p.autoPlayNext)
        row(Id.SKIP_INTRO, "Skip intros automatically", "When Plex has intro markers", p.autoSkipIntro)
        row(Id.SKIP_CREDITS, "Skip credits automatically", "Rolls on to the next episode when enabled above", p.autoSkipCredits)

        header("Audio & subtitles")
        row(Id.AUDIO_LANGUAGE, "Preferred audio language", (p.audioLanguage?.let(::languageLabel) ?: "Any") + " · also remembered when you pick audio")
        row(Id.SUBTITLES_ON, "Subtitles on by default", "In the preferred subtitle language when the file has it", p.subtitlesOn)
        row(Id.SUBTITLE_LANGUAGE, "Preferred subtitle language", p.subtitleLanguage?.let(::languageLabel) ?: "Any")
        row(Id.SUBTITLE_SIZE, "Subtitle size", SubtitleSizes.LABELS[p.subtitleSize.coerceIn(0, SubtitleSizes.LABELS.lastIndex)])
        row(
            Id.PASSTHROUGH, "Audio passthrough",
            "Dolby/DTS sent untouched to a receiver. Volume can't be changed on this device while it plays",
            p.audioPassthrough
        )

        header("Watch party")
        row(Id.ROOM_NAME, "Name shown in rooms", (p.roomName ?: "${Build.MODEL} (device name)") + " · used when you next host or join")
        row(Id.ROOM_CHAT, "Show room messages over the video", "Chat still appears in the room panel when off", p.showRoomChat)

        header("Account")
        row(Id.SERVER, "Plex server", browseHost.server?.name ?: "Not connected")
        row(Id.SIGN_OUT, "Sign out", "Return to the sign-in QR code")

        header("About & troubleshooting")
        row(Id.STREAM_INFO, "Show stream info with the controls", "Direct play or transcode, resolution, codecs, dropped frames", p.showStreamInfo)
        row(Id.RESET, "Reset settings", "Back to the defaults, including audio sync saved per title. Keeps you signed in")
        row(Id.ABOUT, "209 Plex Sync", "Version ${appVersion()} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")

        rows = list
        // In place, so the row that was just toggled keeps focus.
        adapter.update(rows.map { it.second })
    }

    private fun onPick(index: Int) {
        val id = rows.getOrNull(index)?.first ?: return
        val p = browseHost.prefs
        when (id) {
            Id.SKIP_BACK -> return pickSeconds("Skip back", SKIP_BACK_STEPS, p.skipBackSec) { p.skipBackSec = it }
            Id.SKIP_FORWARD -> return pickSeconds("Skip forward", SKIP_FORWARD_STEPS, p.skipForwardSec) { p.skipForwardSec = it }
            Id.CONTROLS_HIDE -> return pickSeconds("Controls hide after", CONTROLS_HIDE_STEPS, p.controlsHideSec) { p.controlsHideSec = it }
            Id.SCREENSAVER -> p.allowScreensaver = !p.allowScreensaver

            Id.DEFAULT_QUALITY -> return pickQuality(advanced = false)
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
            Id.PASSTHROUGH -> p.audioPassthrough = !p.audioPassthrough

            Id.ROOM_NAME -> return editRoomName()
            Id.ROOM_CHAT -> p.showRoomChat = !p.showRoomChat

            Id.SERVER -> {
                val servers = browseHost.servers
                browseHost.showOptions(
                    "Plex server",
                    servers.map { PanelOption(it.name, checked = it.clientIdentifier == browseHost.server?.clientIdentifier) }
                ) { i -> browseHost.switchServer(servers[i]) }
                return
            }
            Id.SIGN_OUT -> {
                browseHost.showOptions("Sign out of Plex?", listOf(PanelOption("Sign out"), PanelOption("Cancel"))) { i ->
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
        val options = list.map { PanelOption(it.label, it.note, checked = it.id == p.qualityId) } +
                if (advanced) emptyList() else listOf(PanelOption("More qualities…", "Exact resolution and bitrate"))
        browseHost.showOptions(if (advanced) "More qualities" else "Default quality", options) { i ->
            val quality = list.getOrNull(i) ?: return@showOptions pickQuality(advanced = true)
            p.qualityId = quality.id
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
        AlertDialog.Builder(context)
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

    @Suppress("DEPRECATION") // getPackageInfo(String, Int) is fine for reading our own version name
    private fun appVersion(): String =
        runCatching { requireContext().packageManager.getPackageInfo(requireContext().packageName, 0).versionName }
            .getOrNull() ?: "?"

    private companion object {
        val SKIP_BACK_STEPS = listOf(5, 10, 15, 30, 60)
        val SKIP_FORWARD_STEPS = listOf(10, 15, 30, 60, 90, 120)
        val CONTROLS_HIDE_STEPS = listOf(3, 5, 8, 15)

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
