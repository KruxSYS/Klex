package com.kruxsys.klex.ui.common

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.kruxsys.klex.R
import com.kruxsys.klex.clickOnDpadCenter
import com.kruxsys.klex.ui.PanelOption

/** Rows of a side-panel list; a checked option shows a tick. Header options are section titles focus skips. */
class OptionsAdapter(
    private var options: List<PanelOption>,
    private val onPick: (Int) -> Unit
) : RecyclerView.Adapter<OptionsAdapter.VH>() {

    class VH(parent: ViewGroup, header: Boolean) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(if (header) R.layout.row_section_header else R.layout.row_option, parent, false)
    ) {
        val check: View? = itemView.findViewById(R.id.optionCheck)
        val label: TextView = itemView.findViewById(R.id.optionLabel)
        val sub: TextView? = itemView.findViewById(R.id.optionSub)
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

    fun isHeader(position: Int): Boolean = options.getOrNull(position)?.header == true

    override fun getItemViewType(position: Int): Int = if (options[position].header) TYPE_HEADER else TYPE_OPTION

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent, viewType == TYPE_HEADER).apply {
        if (viewType == TYPE_HEADER) return@apply
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onPick(p)
        }
        itemView.clickOnDpadCenter()
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val o = options[position]
        holder.label.text = o.label
        if (o.header) return
        holder.check?.isVisible = o.checked
        // The tick is a picture: say it for a screen reader too.
        ViewCompat.setStateDescription(holder.itemView, if (o.checked) holder.itemView.context.getString(R.string.option_selected) else null)
        holder.sub?.text = o.sub ?: ""
        holder.sub?.isVisible = !o.sub.isNullOrBlank()
        holder.itemView.isActivated = o.checked
    }

    private companion object {
        const val TYPE_OPTION = 0
        const val TYPE_HEADER = 1
    }
}
