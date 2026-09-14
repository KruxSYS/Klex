package com.example.plexsync.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.R
import com.example.plexsync.clickOnDpadCenter
import com.example.plexsync.ui.PanelOption

/** Rows of a side-panel list; a checked option shows a tick. */
class OptionsAdapter(
    private var options: List<PanelOption>,
    private val onPick: (Int) -> Unit
) : RecyclerView.Adapter<OptionsAdapter.VH>() {

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_option, parent, false)
    ) {
        val check: TextView = itemView.findViewById(R.id.optionCheck)
        val label: TextView = itemView.findViewById(R.id.optionLabel)
        val sub: TextView = itemView.findViewById(R.id.optionSub)
    }

    fun submit(newOptions: List<PanelOption>) {
        options = newOptions
        @Suppress("NotifyDataSetChanged") // small, fully replaced lists
        notifyDataSetChanged()
    }

    /**
     * Refresh the same list in place (e.g. a toggled setting). ✅ Only changed rows rebind:
     * notifyDataSetChanged recreated every row and dropped focus back to the top of the list.
     */
    fun update(newOptions: List<PanelOption>) {
        if (newOptions.size != options.size) return submit(newOptions)
        val old = options
        options = newOptions
        newOptions.indices.filter { newOptions[it] != old[it] }.forEach(::notifyItemChanged)
    }

    override fun getItemCount() = options.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent).apply {
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onPick(p)
        }
        itemView.clickOnDpadCenter()
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val o = options[position]
        holder.check.text = if (o.checked) "✓" else ""
        holder.label.text = o.label
        holder.sub.text = o.sub ?: ""
        holder.sub.visibility = if (o.sub.isNullOrBlank()) View.GONE else View.VISIBLE
        holder.itemView.isActivated = o.checked
    }
}
