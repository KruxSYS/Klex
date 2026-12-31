package com.kruxsys.klex.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Canvas
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.graphics.withRotation
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.R
import com.kruxsys.klex.ui.common.LookAheadLayoutManager
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.isTvDevice

data class RailItem(val id: String, val icon: Int, val label: String, val badge: String? = null)

/**
 * The navigation menu.
 *
 * TV (Netflix-style): always on screen as a collapsed strip of icons over the screens' left edge
 * (they start their content at `content_padding_start`, clear of it). Opening it (LEFT at a screen's
 * edge, or BACK) widens it to show the labels over a dark gradient, and it collapses as soon as focus
 * leaves it. ✅ While collapsed its rows are blocked from focus, so the only ways in are the same as
 * when it was hidden; nothing about key routing changed.
 *
 * Touch: a drawer that slides in over a dimmed screen. Selecting an item opens its screen.
 */
class NavRail(
    private val rail: ViewGroup,
    private val list: RecyclerView,
    private val serverRow: View,
    private val serverName: TextView,
    private val userRow: View,
    private val userName: TextView,
    private val onUserClick: () -> Unit,
    private val scrim: View,
    private val onSelect: (RailItem) -> Unit,
    private val onServerClick: () -> Unit
) {
    private val railWidth = rail.resources.getDimensionPixelSize(R.dimen.rail_expanded).toFloat()
    private val collapsedWidth = rail.resources.getDimensionPixelSize(R.dimen.rail_collapsed)
    private val tv = rail.isTvDevice
    private var widthAnim: ValueAnimator? = null
    private var items: List<RailItem> = emptyList()
    private var selectedId: String? = null

    var isOpen = false
        private set

    /** Whether the rail's rows may take focus now (a collapsed TV rail may not). */
    val acceptsFocus: Boolean get() = !tv || isOpen

    private val adapter = object : RecyclerView.Adapter<RailVH>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = RailVH(parent).apply {
            itemView.setOnClickListener {
                val p = bindingAdapterPosition
                if (p == RecyclerView.NO_POSITION) return@setOnClickListener
                // ✅ Touch has no focus move to close the menu for us (onFocusMoved never fires), so
                // the selection closes it. On a D-pad, focus landing in the screen already does.
                if (!rail.isTvDevice) close()
                onSelect(items[p])
            }
            itemView.clickOnDpadCenter()
        }

        override fun onBindViewHolder(holder: RailVH, position: Int) {
            val item = items[position]
            holder.icon.setImageResource(item.icon)
            holder.label.text = item.label
            holder.badge.text = item.badge ?: ""
            holder.badge.visibility = if (item.badge != null) View.VISIBLE else View.GONE
            holder.itemView.isActivated = item.id == selectedId
            holder.itemView.contentDescription = item.label
        }
    }

    class RailVH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_rail, parent, false)
    ) {
        val icon: ImageView = itemView.findViewById(R.id.railIcon)
        val label: TextView = itemView.findViewById(R.id.railLabel)
        val badge: TextView = itemView.findViewById(R.id.railBadge)
    }

    init {
        list.layoutManager = LookAheadLayoutManager(rail.context)
        list.adapter = adapter
        list.itemAnimator = null
        if (tv) list.addItemDecoration(MoreRowsArrows())
        // Visual only: rows the list has scrolled partly out of view fade by how much is hidden.
        list.viewTreeObserver.addOnPreDrawListener {
            fadeEdgeRows()
            true
        }
        serverRow.setOnClickListener { onServerClick() }
        serverRow.clickOnDpadCenter()
        userRow.setOnClickListener { onUserClick() }
        userRow.clickOnDpadCenter()

        // ✅ Tapping the dimmed screen closes the menu, and while it's open the scrim swallows taps
        // meant for the content behind it. A D-pad can't reach the scrim, so this is inert on TV.
        scrim.setOnClickListener { close() }
        scrim.isClickable = false

        scrim.visibility = View.GONE
        scrim.alpha = 0f
        if (tv) {
            rail.background = null
            scrim.setBackgroundResource(R.drawable.rail_scrim)
            rail.visibility = View.VISIBLE
            setRailWidth(collapsedWidth)
            blockFocus(true)
        } else {
            rail.visibility = View.GONE
            rail.translationX = -railWidth
        }
    }

    private fun setRailWidth(w: Int) {
        rail.layoutParams = rail.layoutParams.apply { width = w }
    }

    /** Collapsed, the rows can't take focus (they'd be found by UP/DOWN/LEFT searches from the screen). */
    private fun blockFocus(block: Boolean) {
        rail.descendantFocusability = if (block) ViewGroup.FOCUS_BLOCK_DESCENDANTS else ViewGroup.FOCUS_AFTER_DESCENDANTS
    }

    /** TV: widen (open) or narrow (close) the rail; the inner column is clipped, never re-laid out. */
    private fun animateWidth(to: Int) {
        widthAnim?.cancel()
        widthAnim = ValueAnimator.ofInt(rail.layoutParams.width.coerceAtLeast(collapsedWidth), to).apply {
            duration = ANIM_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { setRailWidth(it.animatedValue as Int) }
            start()
        }
    }

    /**
     * A row cut by the list's top (the divider) or bottom fades with the share of it that's hidden, so
     * no half icon or label shows. The focused row always stays opaque. Never touches focus or scroll.
     * ✅ On TV it goes altogether: the arrow stands in its place (MoreRowsArrows), and was drawn over a pale icon.
     */
    private fun fadeEdgeRows() {
        val top = list.paddingTop
        val bottom = list.height - list.paddingBottom
        for (i in 0 until list.childCount) {
            val c = list.getChildAt(i)
            val shown = (minOf(c.bottom, bottom) - maxOf(c.top, top)).coerceAtLeast(0)
            val frac = if (c.height > 0) shown.toFloat() / c.height else 1f
            val ramp = ((frac - FADE_FROM) / (1f - FADE_FROM)).coerceIn(0f, 1f)
            val a = if (frac >= 0.99f || c.hasFocus()) 1f else if (tv) 0f else ramp * ramp
            if (c.alpha != a) c.alpha = a
        }
    }

    /**
     * TV: a small arrow at the end of the list that has more rows. ✅ With the rows ending at the screen's edge nothing
     * said that Settings was below it. Drawn here: requiresFadingEdge doesn't draw on the SHIELD.
     */
    private inner class MoreRowsArrows : RecyclerView.ItemDecoration() {
        private val arrow = AppCompatResources.getDrawable(list.context, R.drawable.ic_expand_more)!!.mutate()
        private val size = list.resources.getDimensionPixelSize(R.dimen.rail_more_arrow)

        override fun onDrawOver(c: Canvas, parent: RecyclerView, state: RecyclerView.State) {
            // Under the icons, in the gap the cut row leaves (it has faded out, see fadeEdgeRows)
            val left = (collapsedWidth - size) / 2
            arrow.setBounds(left, parent.height - size, left + size, parent.height)
            if (hidesRow(parent, first = false)) arrow.draw(c)
            if (hidesRow(parent, first = true)) c.withRotation(180f, left + size / 2f, parent.height / 2f) { arrow.draw(this) }
        }

        /** Whether there is a row past that end; the gap after the last one doesn't count. */
        private fun hidesRow(parent: RecyclerView, first: Boolean): Boolean {
            val row = parent.findViewHolderForAdapterPosition(if (first) 0 else items.lastIndex)?.itemView
                ?: return items.isNotEmpty()
            return if (first) row.top < parent.paddingTop else row.bottom > parent.height - parent.paddingBottom
        }
    }

    fun setItems(newItems: List<RailItem>) {
        items = newItems
        @Suppress("NotifyDataSetChanged") // a handful of rows, rebuilt when libraries change
        adapter.notifyDataSetChanged()
    }

    fun setBadge(id: String, badge: String?) {
        val i = items.indexOfFirst { it.id == id }
        if (i < 0 || items[i].badge == badge) return
        items = items.toMutableList().also { it[i] = it[i].copy(badge = badge) }
        adapter.notifyItemChanged(i)
    }

    fun setSelected(id: String?) {
        val old = items.indexOfFirst { it.id == selectedId }
        selectedId = id
        if (old >= 0) adapter.notifyItemChanged(old)
        val now = items.indexOfFirst { it.id == id }
        if (now >= 0) adapter.notifyItemChanged(now)
    }

    /** The menu label for a destination id, for the touch app bar's title. */
    fun labelFor(id: String?): String? = items.firstOrNull { it.id == id }?.label

    fun setServerName(name: String) {
        serverName.text = name
    }

    /** The Plex Home user above the server; hidden when null (no Home user picked). */
    fun setUserName(name: String?) {
        userName.text = name.orEmpty()
        userRow.visibility = if (name != null) View.VISIBLE else View.GONE
    }

    fun contains(view: View?): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === rail) return true
            v = v.parent as? View
        }
        return false
    }

    /** Open the menu with focus on the current destination's row (touch: just open it). */
    fun focusSelected() {
        open()
        val i = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        list.scrollToPosition(i)
        // Nothing in the menu is focusable in touch mode, so there is no focus to place.
        if (!rail.isTvDevice) return
        list.post {
            (list.findViewHolderForAdapterPosition(i)?.itemView ?: list.getChildAt(0) ?: serverRow).requestFocus()
        }
    }

    /**
     * UP / DOWN between the user row, the server row and the menu items; true when handled here. ✅ From the server row,
     * Android's search could pick a card on the dimmed screen behind the menu as "below", which the
     * activity then refused, so focus stayed stuck on the server row.
     */
    fun moveVertically(focus: View, down: Boolean): Boolean {
        // The user row (Plex Home) sits above the server row: UP from the server reaches it, and it's the top.
        if (focus === userRow) {
            if (down) serverRow.requestFocus()
            return true
        }
        if (focus === serverRow) {
            if (!down) {
                if (userRow.visibility == View.VISIBLE) userRow.requestFocus()
                return true
            }
            val first = list.findViewHolderForAdapterPosition(0)?.itemView
            if (first != null && first.isShown && first.requestFocus()) return true
            list.scrollToPosition(0)
            list.post { (list.findViewHolderForAdapterPosition(0)?.itemView ?: list).requestFocus() }
            return true
        }
        val row = list.findContainingItemView(focus) ?: return false
        val position = list.getChildAdapterPosition(row)
        if (!down && position == 0) return serverRow.requestFocus()
        if (down && position == items.lastIndex) return true
        return false
    }

    /** Called on every focus change: the menu closes once focus has moved somewhere else. */
    fun onFocusMoved(newFocus: View?) {
        // A null focus is transient (a row rebinding); only a real move elsewhere closes the menu.
        if (newFocus == null || contains(newFocus)) return
        if (isOpen) close() else if (tv) blockFocus(true)
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        scrim.isClickable = false
        rail.animate().cancel()
        scrim.animate().cancel()
        if (tv) {
            // ✅ Blocked before it narrows: focus has already left, and it must not come back by a search.
            if (!contains(rail.findFocus())) blockFocus(true)
            animateWidth(collapsedWidth)
            scrim.animate().alpha(0f).setDuration(ANIM_MS)
                .withEndAction { if (!isOpen) scrim.visibility = View.GONE }.start()
            return
        }
        rail.animate()
            .translationX(-railWidth)
            .setDuration(ANIM_MS)
            .setInterpolator(DecelerateInterpolator())
            .setListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (!isOpen) rail.visibility = View.GONE
                }
            })
            .start()
        scrim.animate()
            .alpha(0f)
            .setDuration(ANIM_MS)
            .withEndAction { if (!isOpen) scrim.visibility = View.GONE }
            .start()
    }

    private fun open() {
        if (isOpen) return
        isOpen = true
        rail.animate().cancel()
        scrim.animate().cancel()
        if (tv) {
            blockFocus(false)
            scrim.visibility = View.VISIBLE
            animateWidth(railWidth.toInt())
            scrim.animate().alpha(1f).setDuration(ANIM_MS).start()
            return
        }
        // The keyboard of the screen below (Search) would stay up over the lower half of the menu.
        rail.context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(rail.windowToken, 0)
        rail.visibility = View.VISIBLE
        scrim.visibility = View.VISIBLE
        scrim.isClickable = true
        rail.animate()
            .translationX(0f)
            .setDuration(ANIM_MS)
            .setInterpolator(DecelerateInterpolator())
            .setListener(null)
            .start()
        scrim.animate().alpha(0.85f).setDuration(ANIM_MS).start()
    }

    private companion object {
        const val ANIM_MS = 180L
        /** A rail row less than this much on screen is fully faded out. */
        const val FADE_FROM = 0.65f
    }
}
