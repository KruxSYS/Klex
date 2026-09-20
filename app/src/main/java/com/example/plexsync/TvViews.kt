package com.example.plexsync

import android.view.KeyEvent
import android.view.View

/**
 * The TV "this is selected" cue: scale up and lift while focused. Any focus listener already set
 * on the view keeps running.
 *
 * ✅ TV only. On a touch device this is both pointless (views aren't focusable in touch mode, so it
 * would never fire) and wrong when a keyboard or remote is attached — a phone card should answer a
 * press with a ripple, not a 10-foot zoom. Guarding here rather than at the call sites keeps every
 * shared adapter device-agnostic.
 */
fun View.applyFocusScale(scale: Float = 1.06f) {
    if (!isTvDevice) return
    val previous = onFocusChangeListener
    val lift = 6f * resources.displayMetrics.density
    setOnFocusChangeListener { v, hasFocus ->
        previous?.onFocusChange(v, hasFocus)
        val target = if (hasFocus) scale else 1f
        v.animate()
            .scaleX(target)
            .scaleY(target)
            .translationZ(if (hasFocus) lift else 0f)
            .setDuration(140)
            .start()
    }
}

/**
 * TV remotes: DPAD_CENTER / ENTER must click. A plain OnClickListener isn't enough on every device,
 * so every clickable item gets this as well.
 *
 * Not gated on [DeviceProfile.isTv]: it only forwards a key to the click the view already has, so on
 * a phone it costs nothing and makes a connected keyboard's Enter work.
 */
fun View.clickOnDpadCenter() {
    setOnKeyListener { v, keyCode, event ->
        if (event.action == KeyEvent.ACTION_DOWN &&
            (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
        ) {
            v.performClick()
            true
        } else {
            false
        }
    }
}
