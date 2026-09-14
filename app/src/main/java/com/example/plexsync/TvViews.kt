package com.example.plexsync

import android.view.KeyEvent
import android.view.View

/**
 * TV remotes: DPAD_CENTER / ENTER must click. A plain OnClickListener isn't enough on every device,
 * so every clickable item gets this as well.
 */
/**
 * The TV "this is selected" cue: scale up and lift while focused. Any focus listener already set
 * on the view keeps running.
 */
fun View.applyFocusScale(scale: Float = 1.06f) {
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
