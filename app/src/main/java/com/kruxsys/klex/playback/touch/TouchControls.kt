package com.kruxsys.klex.playback.touch

import android.view.View
import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView

/**
 * Showing and hiding the player's controls on a phone or tablet (TOUCH ONLY; a TV never builds one).
 *
 * ✅ Media3's own timer is off on touch (the activity hands it a timeout of 0): it hid the controls while
 * paused (controllerAutoShow is off for the remote) and during the first buffering, and popped them away
 * with no fade. This owns the timer instead, with [ControlsAutoHide] deciding when to hold, and fades
 * the controller in (150 ms) and out (200 ms, then hideController()).
 *
 * It also keeps the system bars out of the picture while the player is up (immersive, bars come back for a
 * moment with an edge swipe).
 */
@UnstableApi
class TouchControls(
    private val window: Window,
    private val playerView: PlayerView,
    private val player: Player,
    /** Settings › Controls hide after, in effect on touch. */
    private val timeoutMs: () -> Long,
    private val errorHold: () -> Boolean,
    private val panelOpen: () -> Boolean
) {
    private val controller: View?
        get() = playerView.findViewById(androidx.media3.ui.R.id.exo_controller)

    /** Whether the current item has reached READY once (buffering before that keeps the controls up). */
    private var readyOnce = false

    /** A finger on the time bar, or scrubbing the video. */
    var scrubbing = false
        set(value) {
            field = value
            reevaluate(restart = true)
        }

    private var fadingOut = false

    /** Whether the hide timer is running. */
    private var hidePending = false

    private val hideRunnable = Runnable {
        hidePending = false
        fadeOut()
    }

    /** Shown and not on its way out. */
    val isShown: Boolean
        get() = controller?.visibility == View.VISIBLE && !fadingOut

    fun toggle() = if (isShown) fadeOut() else show()

    /** Put the controls back to [visible] at once (a double-tap undoing the first tap's toggle). */
    fun restore(visible: Boolean) {
        if (visible) {
            show()
            controller?.animate()?.cancel()
            controller?.alpha = 1f
        } else {
            hideNow()
        }
    }

    fun show() {
        cancelFadeOut()
        if (controller?.visibility != View.VISIBLE) controller?.alpha = 0f
        playerView.showController()
        reevaluate(restart = true)
    }

    fun hideNow() {
        cancelTimer()
        controller?.animate()?.cancel()
        fadingOut = false
        playerView.hideController()
        controller?.alpha = 1f
    }

    /** From the PlayerView's visibility listener: fade in what just appeared, start the timer. */
    fun onControllerVisibility(visibility: Int) {
        val c = controller ?: return
        if (visibility == View.VISIBLE) {
            if (!fadingOut && c.alpha < 1f) c.animate().alpha(1f).setDuration(FADE_IN_MS).start()
            reevaluate(restart = true)
        } else {
            cancelTimer()
            c.animate().cancel()
            c.alpha = 1f
            fadingOut = false
        }
    }

    /** Any touch on the screen while the player is up: the controls stay a full timeout from now. */
    fun onUserInteraction() {
        if (isShown) reevaluate(restart = true)
    }

    fun onNewItem() {
        readyOnce = false
        reevaluate()
    }

    fun onPlaybackStateChanged(state: Int) {
        if (state == Player.STATE_READY) readyOnce = true
        reevaluate()
    }

    /**
     * Start or stop the hide timer from the current state. [restart] = an interaction: a full timeout from
     * now. ✅ Player state changes don't restart a running timer: a stream that keeps flipping between
     * buffering and ready (a slow connection) otherwise kept the controls up for good.
     */
    fun reevaluate(restart: Boolean = false) {
        if (!isShown) {
            cancelTimer()
            return
        }
        if (ControlsAutoHide.shouldHold(
                playWhenReady = player.playWhenReady,
                state = playState(player.playbackState),
                readyOnce = readyOnce,
                errorHold = errorHold(),
                panelOpen = panelOpen(),
                scrubbing = scrubbing
            )
        ) {
            cancelTimer()
            return
        }
        if (hidePending && !restart) return
        cancelTimer()
        hidePending = true
        playerView.postDelayed(hideRunnable, timeoutMs())
    }

    private fun cancelTimer() {
        playerView.removeCallbacks(hideRunnable)
        hidePending = false
    }

    fun release() {
        cancelTimer()
        controller?.animate()?.cancel()
    }

    private fun fadeOut() {
        val c = controller ?: return
        if (c.visibility != View.VISIBLE || fadingOut) return
        cancelTimer()
        fadingOut = true
        c.animate().alpha(0f).setDuration(FADE_OUT_MS).withEndAction {
            if (!fadingOut) return@withEndAction
            fadingOut = false
            playerView.hideController()
            c.alpha = 1f
        }.start()
    }

    private fun cancelFadeOut() {
        if (!fadingOut) return
        fadingOut = false
        controller?.animate()?.cancel()
        controller?.alpha = 1f
    }

    // ------------------------------------------------------------------ immersive

    /** Bars out of the picture while the player is up; an edge swipe shows them for a moment. */
    fun enterImmersive() {
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun exitImmersive() {
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun playState(state: Int): PlayState = when (state) {
        Player.STATE_BUFFERING -> PlayState.BUFFERING
        Player.STATE_READY -> PlayState.READY
        Player.STATE_ENDED -> PlayState.ENDED
        else -> PlayState.IDLE
    }

    private companion object {
        const val FADE_IN_MS = 150L
        const val FADE_OUT_MS = 200L
    }
}
