package com.kruxsys.klex.playback

import android.view.View
import androidx.core.view.isGone
import androidx.core.view.isVisible

/**
 * Shows and hides one part of the player with a short fade, the same everywhere. ✅ [isShown] is false as soon as it
 * starts to go: a key pressed during the fade counts as pressed without it. With Android's "remove animations" the
 * fades take no time.
 */
class Fader(val view: View) {

    var isShown: Boolean = view.isVisible && view.alpha > 0f
        private set

    fun show() {
        if (isShown && view.isVisible) return
        isShown = true
        view.animate().cancel()
        if (view.isGone) view.alpha = 0f
        view.isVisible = true
        view.animate().alpha(1f).setDuration(IN_MS).withEndAction(null).start()
    }

    fun hide(then: () -> Unit = {}) {
        if (!isShown) return
        isShown = false
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(OUT_MS).withEndAction {
            if (isShown) return@withEndAction
            settle()
            then()
        }.start()
    }

    /** Gone at once: something else takes its place, or the player closes. */
    fun hideNow() {
        isShown = false
        view.animate().cancel()
        settle()
    }

    private fun settle() {
        view.isVisible = false
        view.alpha = 1f
    }

    companion object {
        const val IN_MS = 150L
        const val OUT_MS = 200L
    }
}
