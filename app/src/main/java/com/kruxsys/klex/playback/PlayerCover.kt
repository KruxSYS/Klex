package com.kruxsys.klex.playback

import android.util.TypedValue
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import com.kruxsys.klex.PlexServer
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.loadPlexImage

/**
 * What covers the picture while nothing plays. From pressing Play until the first picture: what is loading, over its
 * artwork. When it fails: why, with Try again (focused on a TV), Playback settings when another track or quality may
 * help, and Back. ✅ Both stay until the player moves on; a message used to disappear after 8 seconds and leave a
 * black screen, and nothing at all showed while a title loaded.
 */
class PlayerCover(
    root: View,
    private val isTouch: Boolean,
    onRetry: () -> Unit,
    onSettings: () -> Unit,
    onBack: () -> Unit
) {
    private enum class State { HIDDEN, LOADING, PROBLEM }

    private val cover: View = root.findViewById(R.id.playerCover)
    private val art: ImageView = root.findViewById(R.id.playerCoverArt)

    private val loading: View = root.findViewById(R.id.playerLoading)
    private val loadingTitle: TextView = root.findViewById(R.id.playerLoadingTitle)
    private val loadingSubtitle: TextView = root.findViewById(R.id.playerLoadingSubtitle)
    private val spinner = DelayedSpinner(root.findViewById(R.id.playerLoadingSpinner))
    private val close: View = root.findViewById(R.id.playerLoadingTop)

    private val problem: View = root.findViewById(R.id.playerProblem)
    private val title: TextView = root.findViewById(R.id.playerProblemTitle)
    private val detail: TextView = root.findViewById(R.id.playerProblemDetail)
    private val buttons: View = root.findViewById(R.id.playerProblemButtons)
    private val retry: TextView = button(root, R.id.playerRetry, onRetry)
    private val settings: TextView = button(root, R.id.playerProblemSettings, onSettings)
    private val back: TextView = button(root, R.id.playerProblemBack, onBack)

    private val fullTitleSize = title.textSize
    private val smallTitleSize = cover.resources.getDimension(R.dimen.text_body)

    private var state = State.HIDDEN
    private var about: ItemTitle? = null

    init {
        root.findViewById<View>(R.id.playerLoadingBack).setOnClickListener { onBack() }
    }

    val isLoading: Boolean get() = state == State.LOADING
    val isShowingProblem: Boolean get() = state == State.PROBLEM

    /** A picture-in-picture window has room for the title only, and no touch reaches it. */
    var small = false
        set(value) {
            field = value
            for (t in listOf(title, loadingTitle)) t.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (value) smallTitleSize else fullTitleSize)
            layOut()
        }

    /** [item] is loading from [server]. Called again with more about the same item, it only fills in what is new. */
    fun showLoading(item: ItemTitle, server: PlexServer?) {
        val before = about.takeIf { isLoading }
        about = item
        loadingTitle.text = item.title
        loadingSubtitle.text = item.subtitle
        if (before == null || (item.art != null && item.art != before.art)) art.loadPlexImage(server, item.art, ART_WIDTH, ART_HEIGHT)
        art.isVisible = true
        cover.setBackgroundResource(R.color.bg)
        enter(State.LOADING)
        spinner.set(true)
        takeFocus()
    }

    /**
     * [overPicture]: the item played, so its last picture stays behind the words. [inRoom]: a viewer following a host
     * leaves the room with Back.
     */
    fun showProblem(problem: PlaybackProblem, overPicture: Boolean, inRoom: Boolean, takeFocus: Boolean) {
        title.text = problem.title
        detail.text = problem.detail
        settings.isVisible = problem.settingsHelp
        back.setText(if (inRoom) R.string.player_error_leave_room else R.string.player_error_back)
        art.isVisible = !overPicture
        if (overPicture) cover.background = null else cover.setBackgroundResource(R.color.bg)
        enter(State.PROBLEM)
        if (takeFocus) takeFocus()
    }

    /** The picture is there: fade away to it, then [after] (unless something else came up meanwhile). */
    fun lift(after: () -> Unit) {
        if (state == State.HIDDEN) return
        leave()
        cover.animate().alpha(0f).setDuration(FADE_MS).withEndAction {
            if (state != State.HIDDEN) return@withEndAction
            gone()
            after()
        }.start()
    }

    fun hide() {
        leave()
        cover.animate().cancel()
        gone()
    }

    /** On a TV the remote is never left without anything to control. */
    fun takeFocus() {
        if (isTouch) return
        if (isLoading) {
            // Nothing to press yet, but the focus must not stay on the screen behind.
            cover.isFocusable = true
            cover.requestFocus()
        } else {
            retry.post { if (isShowingProblem) retry.requestFocus() }
        }
    }

    private fun enter(to: State) {
        cover.animate().cancel()
        cover.alpha = 1f
        if (to != State.LOADING) spinner.hideNow()
        state = to
        layOut()
        cover.isVisible = true
        if (to != State.LOADING) cover.isFocusable = false
    }

    private fun leave() {
        state = State.HIDDEN
        about = null
        spinner.hideNow()
        cover.isFocusable = false
    }

    private fun gone() {
        cover.isVisible = false
        cover.alpha = 1f
        art.loadPlexImage(null, null, 0, 0)
    }

    private fun layOut() {
        if (state == State.HIDDEN) return
        loading.isVisible = isLoading
        problem.isVisible = isShowingProblem
        close.isVisible = isLoading && isTouch && !small
        loadingSubtitle.isVisible = !small && loadingSubtitle.text.isNotEmpty()
        detail.isVisible = !small
        buttons.isVisible = !small
    }

    private fun button(root: View, id: Int, onClick: () -> Unit): TextView = root.findViewById<TextView>(id).apply {
        setOnClickListener { onClick() }
        clickOnDpadCenter()
    }

    private companion object {
        const val FADE_MS = 200L
        const val ART_WIDTH = 1280
        const val ART_HEIGHT = 720
    }
}
