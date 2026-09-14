package com.example.plexsync.ui.settings

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.R
import com.example.plexsync.ui.PanelOption
import com.example.plexsync.ui.browseHost
import com.example.plexsync.ui.common.OptionsAdapter

/** Playback preferences, server switch, sign out. */
class SettingsFragment : Fragment() {

    private lateinit var adapter: OptionsAdapter

    private enum class Row { AUTO_NEXT, SKIP_INTRO, SKIP_CREDITS, SKIP_BACK, SKIP_FORWARD, PASSTHROUGH, SERVER, SIGN_OUT }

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
        val prefs = browseHost.prefs
        // In place, so the row that was just toggled keeps focus.
        adapter.update(
            Row.entries.map { row ->
                when (row) {
                    Row.AUTO_NEXT -> PanelOption("Play next episode automatically", "When an episode ends (host or on your own)", prefs.autoPlayNext)
                    Row.SKIP_INTRO -> PanelOption("Skip intros automatically", "When Plex has intro markers", prefs.autoSkipIntro)
                    Row.SKIP_CREDITS -> PanelOption("Skip credits automatically", "Rolls on to the next episode when enabled above", prefs.autoSkipCredits)
                    Row.SKIP_BACK -> PanelOption("Skip back", "${prefs.skipBackSec} seconds · LEFT while playing, ⏪ and the rewind key")
                    Row.SKIP_FORWARD -> PanelOption("Skip forward", "${prefs.skipForwardSec} seconds · RIGHT while playing, ⏩ and the fast-forward key")
                    Row.PASSTHROUGH -> PanelOption(
                        "Audio passthrough",
                        "Dolby/DTS sent untouched to a receiver. Volume can't be changed on this device while it plays",
                        prefs.audioPassthrough
                    )
                    Row.SERVER -> PanelOption("Plex server", browseHost.server?.name ?: "Not connected")
                    Row.SIGN_OUT -> PanelOption("Sign out", "Return to the sign-in QR code")
                }
            }
        )
    }

    private fun onPick(index: Int) {
        val prefs = browseHost.prefs
        when (Row.entries[index]) {
            Row.AUTO_NEXT -> prefs.autoPlayNext = !prefs.autoPlayNext
            Row.SKIP_INTRO -> prefs.autoSkipIntro = !prefs.autoSkipIntro
            Row.SKIP_CREDITS -> prefs.autoSkipCredits = !prefs.autoSkipCredits
            Row.SKIP_BACK -> {
                pickSeconds("Skip back", SKIP_BACK_STEPS, prefs.skipBackSec) { prefs.skipBackSec = it }
                return
            }
            Row.SKIP_FORWARD -> {
                pickSeconds("Skip forward", SKIP_FORWARD_STEPS, prefs.skipForwardSec) { prefs.skipForwardSec = it }
                return
            }
            Row.PASSTHROUGH -> prefs.audioPassthrough = !prefs.audioPassthrough
            Row.SERVER -> {
                val servers = browseHost.servers
                browseHost.showOptions(
                    "Plex server",
                    servers.map { PanelOption(it.name, checked = it.clientIdentifier == browseHost.server?.clientIdentifier) }
                ) { i -> browseHost.switchServer(servers[i]) }
                return
            }
            Row.SIGN_OUT -> {
                browseHost.showOptions("Sign out of Plex?", listOf(PanelOption("Sign out"), PanelOption("Cancel"))) { i ->
                    if (i == 0) browseHost.signOut()
                }
                return
            }
        }
        render()
    }

    private fun pickSeconds(title: String, steps: List<Int>, current: Int, save: (Int) -> Unit) {
        browseHost.showOptions(title, steps.map { PanelOption("$it seconds", checked = it == current) }) { i ->
            save(steps[i])
            if (view != null) render()
        }
    }

    private companion object {
        val SKIP_BACK_STEPS = listOf(5, 10, 15, 30, 60)
        val SKIP_FORWARD_STEPS = listOf(10, 15, 30, 60, 90, 120)
    }
}
