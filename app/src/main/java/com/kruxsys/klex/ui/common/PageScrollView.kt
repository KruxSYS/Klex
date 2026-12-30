package com.kruxsys.klex.ui.common

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View
import androidx.core.widget.NestedScrollView
import com.kruxsys.klex.R

/**
 * A page that scrolls as one, for a remote too. ✅ Focus on anything that fits on the page's first screen brings
 * the page back to its top: the default scrolls only far enough for the focused button, which left the title above
 * it out of sight.
 */
class PageScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : NestedScrollView(context, attrs) {

    /** A list on the page that scrolls by itself: focus in it brings the whole list into view, not just the row. */
    var innerList: View? = null

    private var focusInInnerList = false
    private val rect = Rect()
    private val margin = resources.getDimensionPixelSize(R.dimen.screen_padding_v)

    override fun requestChildFocus(child: View?, focused: View?) {
        focusInInnerList = generateSequence(focused) { it.parent as? View }.any { it === innerList }
        super.requestChildFocus(child, focused)
    }

    override fun computeScrollDeltaToGetChildRectOnScreen(target: Rect): Int {
        rect.set(target)
        innerList?.takeIf { focusInInnerList }?.let {
            it.getDrawingRect(rect)
            offsetDescendantRectToMyCoords(it, rect)
        }
        rect.bottom += margin
        return if (rect.bottom <= height) -scrollY else super.computeScrollDeltaToGetChildRectOnScreen(rect)
    }
}
