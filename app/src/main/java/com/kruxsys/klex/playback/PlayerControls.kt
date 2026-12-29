package com.kruxsys.klex.playback

import android.view.View
import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.kruxsys.klex.playback.touch.ControlsAutoHide
import com.kruxsys.klex.playback.touch.PlayState

/**
 * Showing and hiding the player's controls, on a TV and on touch.
 *
 * ✅ Media3's own timer is off (the player view gets a timeout of 0): it popped the controls away with no fade, and on
 * touch it hid them while paused and during the first buffering. This owns the timer, with [ControlsAutoHide] deciding
 * when to hold, and the fades ([Fader]'s times).
 *
 * On touch it also keeps the system bars out of the picture while the player is up (immersive, bars come back for a
 * moment with an edge swipe).
 */
@UnstableApi
class PlayerControls(
    private val window: Window,
    private val playerView: PlayerView,
    private val player: Player,
    private val isTouch: Boolean,
    /** Settings › Controls hide after, in effect. */
    private val timeoutMs: () -> Long,
    private val errorHold: () -> Boolean,
    private val panelOpen: () -> Boolean,
    /** They came or started to go. */
    private val onShownChanged: (Boolean) -> Unit
) {
    private val controller: View?
        get() = playerView.findViewById(androidx.media3.ui.R.id.exo_controller)

    /** Whether the current item has reached READY once (buffering before that keeps the controls up). */
    private var readyOnce = false

    /** A finger or the remote on the time bar, or scrubbing the video. */
    var scrubbing = false
        set(value) {
            field = value
            reevaluate(restart = true)
        }

    /** A panel is open over the player: the controls leave the picture, but stay in place for the focus to return to. */
    var behindPanel = false
        set(value) {
            if (field == value) return
            field = value
            fade()
            report()
            reevaluate(restart = true)
        }

    private var fadingOut = false
    private var reported = false

    /** Whether the hide timer is running. */
    private var hidePending = false

    private val hideRunnable = Runnable {
        hidePending = false
        hide()
    }

    init {
        playerView.controllerShowTimeoutMs = 0
    }

    /** Up and not on their way out. ✅ Keys and taps go by this: during the fade the controls count as hidden. */
    val isShown: Boolean
        get() = controller?.visibility == View.VISIBLE && !fadingOut

    fun toggle() = if (isShown) hide() else show()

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
        fadingOut = false
        val c = controller ?: return
        if (c.visibility != View.VISIBLE) c.alpha = 0f
        playerView.showController()
        fade()
        report()
        reevaluate(restart = true)
    }

    fun hide() {
        val c = controller ?: return
        if (c.visibility != View.VISIBLE || fadingOut) return
        cancelTimer()
        fadingOut = true
        report()
        fade()
    }

    fun hideNow() {
        cancelTimer()
        fadingOut = false
        controller?.animate()?.cancel()
        playerView.hideController()
        controller?.alpha = 1f
        report()
    }

    /** From the PlayerView's visibility listener: it may show or hide them itself. */
    fun onControllerVisibility(visibility: Int) {
        if (visibility == View.VISIBLE) {
            fade()
            reevaluate(restart = true)
        } else {
            cancelTimer()
            fadingOut = false
            controller?.animate()?.cancel()
            controller?.alpha = 1f
        }
        report()
    }

    private fun fade() {
        val c = controller ?: return
        if (c.visibility != View.VISIBLE) return
        val to = if (fadingOut || behindPanel) 0f else 1f
        c.animate().cancel()
        c.animate().alpha(to).setDuration(if (to == 1f) Fader.IN_MS else Fader.OUT_MS).withEndAction {
            if (!fadingOut) return@withEndAction
            fadingOut = false
            playerView.hideController()
            c.alpha = 1f
        }.start()
    }

    private fun report() {
        val shown = isShown && !behindPanel
        if (shown == reported) return
        reported = shown
        onShownChanged(shown)
    }

    /** Any touch or key while the player is up: the controls stay a full timeout from now. */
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
                // A paused picture on a TV is left alone after a while; on touch the controls are the way to go on.
                playWhenReady = player.playWhenReady || !isTouch,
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

    // ------------------------------------------------------------------ immersive (touch)

    /** Bars out of the picture while the player is up; an edge swipe shows them for a moment. */
    fun enterImmersive() {
        if (!isTouch) return
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun exitImmersive() {
        if (!isTouch) return
        WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
    }

    private fun playState(state: Int): PlayState = when (state) {
        Player.STATE_BUFFERING -> PlayState.BUFFERING
        Player.STATE_READY -> PlayState.READY
        Player.STATE_ENDED -> PlayState.ENDED
        else -> PlayState.IDLE
    }
}
