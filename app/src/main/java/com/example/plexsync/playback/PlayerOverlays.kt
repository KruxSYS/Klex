package com.example.plexsync.playback

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerView
import com.example.plexsync.BackAwareEditText
import com.example.plexsync.R

/**
 * Text drawn over the app: the brief message toast (over everything), and, inside the player
 * controller, the now-playing line, the room line and the chat keyboard.
 */
@UnstableApi
class PlayerOverlays(
    private val root: ViewGroup,
    private val playerView: PlayerView
) {
    private val context: Context = root.context
    private val nowPlayingTv: TextView? = playerView.findViewById(R.id.exo_now_playing)
    private val roomTv: TextView? = playerView.findViewById(R.id.exo_clients)

    private val messageTv: TextView = TextView(context).apply {
        visibility = View.GONE
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        textSize = 15f
        val pad = (14 * resources.displayMetrics.density).toInt()
        setPadding(pad * 3 / 2, pad, pad * 3 / 2, pad)
        setTextColor(0xFFF2F4F7.toInt())
        setBackgroundResource(R.drawable.side_panel_bg)
        elevation = 40 * resources.displayMetrics.density
    }

    private val hideMessage = Runnable {
        messageTv.animate()
            .alpha(0f)
            .setDuration(450)
            .withEndAction {
                messageTv.visibility = View.GONE
                messageTv.alpha = 1f
            }
            .start()
    }

    private var prevControllerTimeoutMs: Int? = null
    private var prevControllerHideOnTouch: Boolean? = null
    private var closeKeyboard: (() -> Unit)? = null

    val isKeyboardOpen: Boolean get() = closeKeyboard != null

    init {
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = (24 * context.resources.displayMetrics.density).toInt()
        }
        root.addView(messageTv, lp)
    }

    fun showMessage(text: String, fromName: String? = null) {
        // ✅ The hide is posted on the view itself, not a lifecycle-cancelled job: onStop used to
        // cancel it and leave the message up for good.
        messageTv.removeCallbacks(hideMessage)
        // A fade still running from the previous message would otherwise hide this one early.
        messageTv.animate().cancel()

        messageTv.text = if (!fromName.isNullOrBlank()) "$fromName: $text" else text
        messageTv.alpha = 1f
        messageTv.visibility = View.VISIBLE
        messageTv.bringToFront()
        messageTv.postDelayed(hideMessage, MESSAGE_VISIBLE_MS)
    }

    fun setNowPlaying(line: String?) {
        val tv = nowPlayingTv ?: return
        tv.visibility = if (line == null) View.GONE else View.VISIBLE
        tv.text = line ?: ""
    }

    fun setRoom(text: String?) {
        val tv = roomTv ?: return
        tv.visibility = if (text == null) View.GONE else View.VISIBLE
        tv.text = text ?: ""
    }

    /** Close the chat keyboard if it's open; returns whether it was. */
    fun closeKeyboardIfOpen(): Boolean {
        val close = closeKeyboard ?: return false
        close()
        return true
    }

    fun openKeyboard(onSend: (String) -> Unit) {
        lockControllerVisible()

        val overlay = playerView.findViewById<FrameLayout>(R.id.keyboard_overlay)
        val input = playerView.findViewById<BackAwareEditText>(R.id.keyboard_text)
        val sendBtn = playerView.findViewById<Button>(R.id.keyboard_send)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager

        fun close() {
            closeKeyboard = null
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

        closeKeyboard = { close() }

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

    fun release() {
        messageTv.removeCallbacks(hideMessage)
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

    private companion object {
        const val MESSAGE_VISIBLE_MS = 2500L
    }
}
