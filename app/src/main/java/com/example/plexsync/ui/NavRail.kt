package com.example.plexsync.ui

import android.animation.ValueAnimator
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.R
import com.example.plexsync.clickOnDpadCenter

data class RailItem(val id: String, val icon: Int, val label: String, val badge: String? = null)

/**
 * The always-visible navigation rail: icons when collapsed, expanding with labels (over a dimmed
 * screen) while it has focus. Selecting an item opens its screen.
 */
class NavRail(
    private val rail: ViewGroup,
    private val list: RecyclerView,
    private val serverRow: View,
    private val serverName: TextView,
    private val scrim: View,
    private val onSelect: (RailItem) -> Unit,
    private val onServerClick: () -> Unit
) {
    private val collapsedWidth = rail.resources.getDimensionPixelSize(R.dimen.rail_collapsed)
    private val expandedWidth = rail.resources.getDimensionPixelSize(R.dimen.rail_expanded)
    private var items: List<RailItem> = emptyList()
    private var selectedId: String? = null
    private var expanded = false
    private var animator: ValueAnimator? = null

    private val adapter = object : RecyclerView.Adapter<RailVH>() {
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = RailVH(parent).apply {
            itemView.setOnClickListener {
                val p = bindingAdapterPosition
                if (p != RecyclerView.NO_POSITION) onSelect(items[p])
            }
            itemView.clickOnDpadCenter()
        }

        override fun onBindViewHolder(holder: RailVH, position: Int) {
            val item = items[position]
            holder.icon.setImageResource(item.icon)
            holder.label.text = item.label
            holder.badge.text = item.badge ?: ""
            holder.badge.visibility = if (item.badge != null && expanded) View.VISIBLE else View.GONE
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
        list.layoutManager = LinearLayoutManager(rail.context)
        list.adapter = adapter
        list.itemAnimator = null
        serverRow.setOnClickListener { onServerClick() }
        serverRow.clickOnDpadCenter()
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

    fun setServerName(name: String) {
        serverName.text = name
    }

    fun contains(view: View?): Boolean {
        var v: View? = view
        while (v != null) {
            if (v === rail) return true
            v = v.parent as? View
        }
        return false
    }

    /** Focus the current destination's row (not whichever row happens to be nearest). */
    fun focusSelected() {
        val i = items.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
        list.scrollToPosition(i)
        list.post {
            (list.findViewHolderForAdapterPosition(i)?.itemView ?: list.getChildAt(0) ?: serverRow).requestFocus()
        }
    }

    /** Called on every focus change: expand while focus is inside the rail. */
    fun onFocusMoved(newFocus: View?) {
        val shouldExpand = contains(newFocus)
        if (shouldExpand == expanded) return
        expanded = shouldExpand
        animateWidth(if (expanded) expandedWidth else collapsedWidth)
        @Suppress("NotifyDataSetChanged") // badges only show while expanded
        adapter.notifyDataSetChanged()
    }

    private fun animateWidth(target: Int) {
        animator?.cancel()
        val start = rail.layoutParams.width
        scrim.visibility = View.VISIBLE
        animator = ValueAnimator.ofInt(start, target).apply {
            duration = 160
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val w = it.animatedValue as Int
                rail.layoutParams = rail.layoutParams.apply { width = w }
                val fraction = (w - collapsedWidth).toFloat() / (expandedWidth - collapsedWidth)
                scrim.alpha = fraction.coerceIn(0f, 1f) * 0.85f
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    if (!expanded) scrim.visibility = View.GONE
                }
            })
            start()
        }
    }
}
