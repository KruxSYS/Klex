package com.kruxsys.klex.playback

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.DefaultTimeBar

/**
 * The player's time bar. It may sit at `exo_progress`, unlike other custom views: Media3 casts that id to `TimeBar`,
 * which this is.
 */
@UnstableApi
class KlexTimeBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : DefaultTimeBar(context, attrs) {

    private var durationMs = 0L
    private var lastKeyAt = 0L

    override fun setDuration(duration: Long) {
        super.setDuration(duration)
        durationMs = duration.coerceAtLeast(0L)
    }

    /** ✅ LEFT and RIGHT never leave the bar: at 0:00 the focus used to jump to the button below it. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val sideways = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        if (!sideways || !isEnabled) return super.onKeyDown(keyCode, event)
        val step = if (event.repeatCount == 0) ScrubSpeed.pressMs(durationMs)
        else ScrubSpeed.holdMs(event.eventTime - event.downTime, event.eventTime - lastKeyAt, durationMs)
        lastKeyAt = event.eventTime
        setKeyTimeIncrement(step)
        super.onKeyDown(keyCode, event)
        return true
    }
}
