package com.kruxsys.klex.playback

import android.view.View
import android.widget.TextView
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter

/**
 * What covers the picture while nothing plays: the error view, with Try again (focused on a TV), Playback settings
 * when another track or quality may help, and Back. ✅ It stays until something loads or the player closes; the
 * message used to disappear after 8 seconds and leave a black screen.
 */
class PlayerCover(
    root: View,
    private val isTouch: Boolean,
    onRetry: () -> Unit,
    onSettings: () -> Unit,
    onBack: () -> Unit
) {
    private val cover: View = root.findViewById(R.id.playerCover)
    private val title: TextView = root.findViewById(R.id.playerProblemTitle)
    private val detail: TextView = root.findViewById(R.id.playerProblemDetail)
    private val buttons: View = root.findViewById(R.id.playerProblemButtons)
    private val retry: TextView = button(root, R.id.playerRetry, onRetry)
    private val settings: TextView = button(root, R.id.playerProblemSettings, onSettings)
    private val back: TextView = button(root, R.id.playerProblemBack, onBack)

    val isShowingProblem: Boolean get() = cover.visibility == View.VISIBLE

    /** A picture-in-picture window has room for the title only, and no touch reaches it. */
    var small = false
        set(value) {
            field = value
            detail.visibility = if (value) View.GONE else View.VISIBLE
            buttons.visibility = if (value) View.GONE else View.VISIBLE
        }

    /** [inRoom]: a viewer following a host leaves the room with Back. */
    fun showProblem(problem: PlaybackProblem, inRoom: Boolean, takeFocus: Boolean) {
        title.text = problem.title
        detail.text = problem.detail
        settings.visibility = if (problem.settingsHelp) View.VISIBLE else View.GONE
        back.setText(if (inRoom) R.string.player_error_leave_room else R.string.player_error_back)
        cover.visibility = View.VISIBLE
        if (takeFocus) requestFocus()
    }

    fun hide() {
        cover.visibility = View.GONE
    }

    /** On a TV the remote is never left without anything to control. */
    fun requestFocus() {
        if (!isTouch) retry.post { if (isShowingProblem) retry.requestFocus() }
    }

    private fun button(root: View, id: Int, onClick: () -> Unit): TextView = root.findViewById<TextView>(id).apply {
        setOnClickListener { onClick() }
        clickOnDpadCenter()
    }
}
