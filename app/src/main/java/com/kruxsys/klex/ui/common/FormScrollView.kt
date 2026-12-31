package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.widget.EditText
import android.widget.ScrollView
import com.kruxsys.klex.R

/**
 * A form that keeps the field being typed in whole above the keyboard.
 * ✅ A ScrollView scrolls to it when the keyboard takes part of its height, but before the box centred in it has moved
 * for the new height, and after that only as far as the cursor: half of the field stayed under a TV's keyboard.
 */
class FormScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ScrollView(context, attrs) {

    private val rect = Rect()
    private val margin = resources.getDimensionPixelSize(R.dimen.screen_padding_v)
    private var laidOutHeight = 0

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (height == laidOutHeight) return
        laidOutHeight = height
        if (findFocus() is EditText) scrollBy(0, computeScrollDeltaToGetChildRectOnScreen(rect))
    }

    override fun computeScrollDeltaToGetChildRectOnScreen(target: Rect): Int {
        val field = findFocus() as? EditText ?: return super.computeScrollDeltaToGetChildRectOnScreen(target)
        field.getDrawingRect(rect)
        offsetDescendantRectToMyCoords(field, rect)
        rect.top -= margin
        rect.bottom += margin
        return super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }
}
