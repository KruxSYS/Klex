package com.example.plexsync

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView

class SessionsAdapter(
    private val onClick: (ActivityTautulli.SessionRow) -> Unit,
    private val onFocus: ((sessionId: String) -> Unit)? = null
) : ListAdapter<ActivityTautulli.SessionRow, SessionsAdapter.VH>(DIFF) {

    init { setHasStableIds(true) }

    private var selectedSessionId: String? = null

    fun setSelectedSessionId(id: String?) {
        selectedSessionId = id
        notifyDataSetChanged()
    }

    override fun getItemId(position: Int): Long {
        val id = getItem(position).sessionId
        return id.hashCode().toLong()
    }

    fun indexOfSessionId(sessionId: String?): Int {
        if (sessionId.isNullOrBlank()) return -1
        val list = currentList
        for (i in list.indices) if (list[i].sessionId == sessionId) return i
        return -1
    }

    fun getSessionIdAt(position: Int): String? =
        currentList.getOrNull(position)?.sessionId

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.row_session, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)

        holder.user.text = item.user
        holder.title.text = item.title
        holder.details.text = item.details

        holder.itemView.isEnabled = item.clickable
        holder.itemView.isClickable = item.clickable
        holder.itemView.isFocusable = item.clickable
        holder.itemView.isFocusableInTouchMode = item.clickable
        holder.itemView.alpha = if (item.clickable) 1.0f else 0.7f

        // Keep a persistent "selected" visual state (optional, but useful)
        holder.itemView.isActivated = (item.sessionId == selectedSessionId)

        holder.itemView.onFocusChangeListener = View.OnFocusChangeListener { _, hasFocus ->
            if (hasFocus) onFocus?.invoke(item.sessionId)
        }

        // IMPORTANT: don't capture stale "item" for clicks after list updates
        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                val cur = getItem(pos)
                if (cur.clickable) onClick(cur)
            }
        }
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val user: TextView = v.findViewById(R.id.rowUser)
        val title: TextView = v.findViewById(R.id.rowTitle)
        val details: TextView = v.findViewById(R.id.rowDetails)
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<ActivityTautulli.SessionRow>() {
            override fun areItemsTheSame(
                oldItem: ActivityTautulli.SessionRow,
                newItem: ActivityTautulli.SessionRow
            ): Boolean = oldItem.sessionId == newItem.sessionId

            override fun areContentsTheSame(
                oldItem: ActivityTautulli.SessionRow,
                newItem: ActivityTautulli.SessionRow
            ): Boolean = oldItem == newItem
        }
    }
}
