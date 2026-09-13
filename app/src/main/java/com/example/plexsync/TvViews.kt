package com.example.plexsync

import android.view.KeyEvent
import android.view.View

/**
 * TV remotes: DPAD_CENTER / ENTER must click. A plain OnClickListener isn't enough on every device,
 * so every clickable item gets this as well.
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
