package com.example.plexsync.playback

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import com.example.plexsync.R

/** The brief message toast shown over everything (room messages, sync notices, hints). */
class PlayerOverlays(root: ViewGroup) {

    private val messageTv: TextView = TextView(root.context).apply {
        visibility = View.GONE
        isFocusable = false
        isFocusableInTouchMode = false
        isClickable = false
        textSize = 15f
        val pad = (14 * resources.displayMetrics.density).toInt()
        setPadding(pad * 3 / 2, pad, pad * 3 / 2, pad)
        setTextColor(context.getColor(R.color.overlay_text))
        setBackgroundResource(R.drawable.pill_overlay)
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

    init {
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            topMargin = (24 * root.context.resources.displayMetrics.density).toInt()
        }
        root.addView(messageTv, lp)
    }

    /** [visibleMs]: how long it stays up (errors get longer to be read). */
    fun showMessage(text: String, fromName: String? = null, visibleMs: Long = MESSAGE_VISIBLE_MS) {
        // ✅ The hide is posted on the view itself, not a lifecycle-cancelled job: onStop used to
        // cancel it and leave the message up for good.
        messageTv.removeCallbacks(hideMessage)
        // A fade still running from the previous message would otherwise hide this one early.
        messageTv.animate().cancel()

        messageTv.text = if (!fromName.isNullOrBlank()) "$fromName: $text" else text
        messageTv.alpha = 1f
        messageTv.visibility = View.VISIBLE
        messageTv.bringToFront()
        messageTv.postDelayed(hideMessage, visibleMs)
    }

    fun release() {
        messageTv.removeCallbacks(hideMessage)
    }

    companion object {
        private const val MESSAGE_VISIBLE_MS = 2500L
        const val ERROR_VISIBLE_MS = 8000L
    }
}
