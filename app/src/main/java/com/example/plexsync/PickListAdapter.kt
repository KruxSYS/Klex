package com.example.plexsync

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

data class PickRow(
    val title: String,
    val sub: String,
    val onPick: () -> Unit
)

class PickListAdapter(
    private var rows: List<PickRow>
) : RecyclerView.Adapter<PickListAdapter.VH>() {

    fun submit(newRows: List<PickRow>) {
        rows = newRows
        notifyDataSetChanged()
    }

    inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_pick_item, parent, false)
    ) {
        val row: LinearLayout = itemView.findViewById(R.id.pickRow)
        val title: TextView = itemView.findViewById(R.id.pickRowTitle)
        val sub: TextView = itemView.findViewById(R.id.pickRowSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent)
    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val r = rows[position]
        holder.title.text = r.title
        holder.sub.text = r.sub
        holder.itemView.isFocusable = true
        holder.itemView.isFocusableInTouchMode = true
        holder.itemView.isClickable = true
        holder.row.setOnClickListener { r.onPick() }

        // DPAD OK/ENTER triggers click reliably
        holder.row.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                holder.row.performClick()
                true
            } else false
        }
    }
}
