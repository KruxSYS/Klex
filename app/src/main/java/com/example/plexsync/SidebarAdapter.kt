package com.example.plexsync

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class SidebarAdapter<T>(
    private var items: List<T>,
    private val toText: (T) -> String,
    private val onClick: (T) -> Unit
) : RecyclerView.Adapter<SidebarAdapter<T>.VH>() {

    private var selectedIndex: Int = -1

    fun submit(newItems: List<T>) {
        items = newItems
        // Keep selection if possible; otherwise clear
        if (selectedIndex !in items.indices) selectedIndex = -1
        notifyDataSetChanged()
    }

    fun setSelected(predicate: (T) -> Boolean) {
        val idx = items.indexOfFirst(predicate)
        if (idx != -1 && idx != selectedIndex) {
            val old = selectedIndex
            selectedIndex = idx
            if (old != -1) notifyItemChanged(old)
            notifyItemChanged(idx)
        }
    }

    fun clearSelection() {
        val old = selectedIndex
        selectedIndex = -1
        if (old != -1) notifyItemChanged(old)
    }

    /** ✅ NEW: let the Activity scroll/focus the selected row */
    fun getSelectedIndex(): Int = selectedIndex

    /** ✅ NEW: utility for Activity */
    fun indexOfFirst(pred: (T) -> Boolean): Int = items.indexOfFirst(pred)

    /** ✅ NEW: optional getter */
    fun getItemAt(position: Int): T? = items.getOrNull(position)

    inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_sidebar_item, parent, false)
    ) {
        val text: TextView = itemView.findViewById(R.id.text)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent)

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.text.text = toText(item)

        // ✅ Sticky selection state (persists even when focus moves)
        holder.itemView.isActivated = (position == selectedIndex)

        holder.itemView.setOnClickListener {
            val old = selectedIndex
            selectedIndex = position
            if (old != -1) notifyItemChanged(old)
            notifyItemChanged(position)
            onClick(item)
        }

        // ✅ DPAD_CENTER / ENTER triggers click reliably
        holder.itemView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                holder.itemView.performClick()
                true
            } else false
        }
    }

    override fun getItemCount(): Int = items.size
}
