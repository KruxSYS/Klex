package com.kruxsys.klex.playback

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.updateLayoutParams
import com.kruxsys.klex.R

/** The brief message toast shown over everything (room messages, sync notices, hints). */
class PlayerOverlays(root: ViewGroup, /** What the message must stay below, px: the status bar, a cutout, the app bar */ private val topInset: () -> Int) {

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

    private val message = Fader(messageTv)
    private val hideMessage = Runnable { message.hide() }

    init {
        val lp = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            setMargins(dp(24), dp(24), dp(24), 0)
        }
        root.addView(messageTv, lp)
    }

    private fun dp(value: Int) = (value * messageTv.resources.displayMetrics.density).toInt()


    fun showMessage(text: String, fromName: String? = null) {
        // ✅ The hide is posted on the view itself, not a lifecycle-cancelled job: onStop used to
        // cancel it and leave the message up for good.
        messageTv.removeCallbacks(hideMessage)
        messageTv.updateLayoutParams<ViewGroup.MarginLayoutParams> { topMargin = maxOf(dp(24), topInset() + dp(8)) }
        messageTv.text = if (!fromName.isNullOrBlank()) "$fromName: $text" else text
        message.show()
        messageTv.bringToFront()
        messageTv.postDelayed(hideMessage, MESSAGE_VISIBLE_MS)
    }

    fun release() {
        messageTv.removeCallbacks(hideMessage)
    }

    companion object {
        private const val MESSAGE_VISIBLE_MS = 2500L
    }
}
