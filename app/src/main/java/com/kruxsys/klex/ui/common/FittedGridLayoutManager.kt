package com.kruxsys.klex.ui.common

import android.content.Context
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.DeviceProfile

/**
 * A grid whose columns follow its width: [fit] sets them as soon as the width is known, and again when a phone is
 * turned or its window resized. ✅ That happens inside the layout itself. The screens did it from
 * onConfigurationChanged, where the list still has the old width, so the columns were always those of the way the
 * phone was held before; and one layout with the wrong number of them loses the place in the list.
 */
open class FittedGridLayoutManager(context: Context, spanCount: Int) : GridLayoutManager(context, spanCount) {

    /**
     * Takes the width from [getWidth], not from the list, which may not have it yet. Runs during a layout: it may
     * change [getSpanCount], but not the adapter.
     */
    var fit: (() -> Unit)? = null

    private val resizes = DeviceProfile.isTouch(context)
    private var fittedWidth = 0

    /** The cells' insets may depend on the columns, and are only worked out again when asked. */
    private val realign = View.OnLayoutChangeListener { v, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (oldRight > oldLeft && right - left != oldRight - oldLeft) v.post {
            if (!v.isAttachedToWindow) return@post
            (v as RecyclerView).invalidateItemDecorations()
            backToPlace()
        }
    }

    /**
     * The first item on screen before the device was turned, until the list is scrolled. ✅ Every turn starts the
     * list with the row that has this item in it; turned back, the start of that row was the new place, and the list
     * crept up with each turn.
     */
    private var place = RecyclerView.NO_POSITION

    private fun backToPlace() {
        val first = findFirstVisibleItemPosition()
        if (place <= 0 || place >= itemCount || first == RecyclerView.NO_POSITION) return
        val row = { position: Int -> spanSizeLookup.getSpanGroupIndex(position, spanCount) }
        if (row(first) != row(place)) super.scrollToPositionWithOffset(place, 0)
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        if (dy != 0) place = RecyclerView.NO_POSITION
        return super.scrollVerticallyBy(dy, recycler, state)
    }

    override fun scrollToPositionWithOffset(position: Int, offset: Int) {
        place = RecyclerView.NO_POSITION
        super.scrollToPositionWithOffset(position, offset)
    }

    override fun scrollToPosition(position: Int) {
        place = RecyclerView.NO_POSITION
        super.scrollToPosition(position)
    }

    override fun calculateExtraLayoutSpace(state: RecyclerView.State, extraLayoutSpace: IntArray) {
        super.calculateExtraLayoutSpace(state, extraLayoutSpace)
        keepFocusLaidOut(extraLayoutSpace)
    }

    override fun onAttachedToWindow(view: RecyclerView) {
        super.onAttachedToWindow(view)
        if (resizes) view.addOnLayoutChangeListener(realign)
    }

    override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) {
        super.onDetachedFromWindow(view, recycler)
        view.removeOnLayoutChangeListener(realign)
    }

    /**
     * ✅ Off (no grid here animates its items): with it, GridLayoutManager moves the list up by a row at every layout
     * while a row ends exactly at the list's top edge. It takes that row as its reference, then finds it off screen and
     * puts it at the top. A jump to a letter lands exactly there, so a few images loading walked the list back up.
     */
    override fun supportsPredictiveItemAnimations(): Boolean = false

    override fun onAddFocusables(list: RecyclerView, views: ArrayList<View>, direction: Int, focusableMode: Int): Boolean =
        isEmptyList || super.onAddFocusables(list, views, direction, focusableMode)

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        // ✅ Also runs while the list is only being measured, sometimes for another width: nothing here may ask for
        // a new layout, or the two widths take turns forever.
        if (width > 0 && width != fittedWidth && (fittedWidth == 0 || resizes)) {
            if (fittedWidth != 0 && place == RecyclerView.NO_POSITION) place = findFirstVisibleItemPosition()
            fittedWidth = width
            fit?.invoke()
        }
        super.onLayoutChildren(recycler, state)
    }
}
