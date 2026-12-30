package com.kruxsys.klex.ui.common

import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView

/** A page's top part, a view made elsewhere, as the first item of its list: it scrolls away with the rows. */
class HeaderAdapter(private val header: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    var shown = true
        set(value) {
            if (field == value) return
            field = value
            if (value) notifyItemInserted(0) else notifyItemRemoved(0)
        }

    override fun getItemCount() = if (shown) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        header.detach()
        return object : RecyclerView.ViewHolder(header) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit

    companion object {
        /**
         * Puts [header] above [rows] in [list], as wide as the list with its padding. ✅ On touch only: fixed above
         * the rows, a hero took a third of a phone's screen for good. A TV keeps it fixed, it follows the focus.
         */
        fun scrollWith(list: RecyclerView, header: View, rows: RecyclerView.Adapter<*>): HeaderAdapter {
            header.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = -list.paddingStart
                marginEnd = -list.paddingEnd
                topMargin = -list.paddingTop
            }
            return HeaderAdapter(header).also { list.adapter = ConcatAdapter(it, rows) }
        }
    }
}

/** Takes the view out of its parent, if it has one. */
fun View.detach() {
    (parent as? ViewGroup)?.removeView(this)
}
