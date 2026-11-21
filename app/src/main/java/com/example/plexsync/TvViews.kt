package com.example.plexsync

import android.content.Context
import android.content.ContextWrapper
import android.view.KeyEvent
import android.view.View
import android.view.ViewConfiguration

/**
 * The TV "this is selected" cue: scale up and lift while focused. Any focus listener already set
 * on the view keeps running.
 *
 * ✅ TV only. On a touch device this is both pointless (views aren't focusable in touch mode, so it
 * would never fire) and wrong when a keyboard or remote is attached — a phone card should answer a
 * press with a ripple, not a 10-foot zoom. Guarding here rather than at the call sites keeps every
 * shared adapter device-agnostic.
 */
private val FOCUS_INTERPOLATOR = android.view.animation.DecelerateInterpolator()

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
            .setInterpolator(FOCUS_INTERPOLATOR)
            .setDuration(150)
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

/** An activity that swallows OK until it's released, so a hold that opened a list doesn't also pick from it. */
interface HoldKeySink {
    fun swallowCenterUntilUp()
}

/**
 * Like [clickOnDpadCenter], plus holding OK calls [onHold] (a long press on touch). A short press
 * clicks on release instead of on the press, and only when the press started on this view: an OK
 * released here after it opened this screen elsewhere must not click.
 */
fun View.clickOrHoldOnDpadCenter(onHold: (View) -> Unit) {
    var pressed = false
    var held = false
    setOnKeyListener { v, keyCode, event ->
        if (keyCode != KeyEvent.KEYCODE_DPAD_CENTER && keyCode != KeyEvent.KEYCODE_ENTER) return@setOnKeyListener false
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    pressed = true
                    held = false
                } else if (pressed && !held && event.eventTime - event.downTime >= ViewConfiguration.getLongPressTimeout()) {
                    held = true
                    pressed = false
                    // The repeats and the release now go wherever focus moves; the activity drops them.
                    (v.context.findActivity() as? HoldKeySink)?.swallowCenterUntilUp()
                    onHold(v)
                }
                true
            }
            KeyEvent.ACTION_UP -> {
                val click = pressed && !event.isCanceled
                pressed = false
                if (click) v.performClick()
                click
            }
            else -> false
        }
    }
    setOnLongClickListener { v ->
        onHold(v)
        true
    }
}

internal fun Context.findActivity(): Context? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is android.app.Activity) return c
        c = c.baseContext
    }
    return null
}
