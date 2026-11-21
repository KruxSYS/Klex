package com.example.plexsync.ui.common

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.example.plexsync.HomeUser
import com.example.plexsync.R
import com.example.plexsync.applyFocusScale
import com.example.plexsync.clickOnDpadCenter

/** "Who's watching?": a centred row of square avatars (an initial on a colour per user). */
class ProfileAdapter(
    private val users: List<HomeUser>,
    private val onPick: (Int) -> Unit
) : RecyclerView.Adapter<ProfileAdapter.VH>() {

    class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.item_profile, parent, false)
    ) {
        val avatar: TextView = itemView.findViewById(R.id.profileAvatar)
        val lock: ImageView = itemView.findViewById(R.id.profileLock)
        val name: TextView = itemView.findViewById(R.id.profileName)
        val badge: TextView = itemView.findViewById(R.id.profileBadge)
    }

    override fun getItemCount() = users.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(parent).apply {
        itemView.setOnClickListener {
            val p = bindingAdapterPosition
            if (p != RecyclerView.NO_POSITION) onPick(p)
        }
        itemView.clickOnDpadCenter()
        itemView.applyFocusScale(CARD_FOCUS_SCALE)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val u = users[position]
        holder.avatar.text = u.title.trim().take(1).uppercase()
        holder.avatar.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(holder.itemView.context, COLORS[Math.floorMod(u.id.hashCode(), COLORS.size)])
        )
        holder.lock.visibility = if (u.protected) View.VISIBLE else View.GONE
        holder.name.text = u.title
        holder.badge.text = if (u.admin) "owner" else ""
        holder.itemView.contentDescription = listOfNotNull(u.title, u.badge).joinToString(", ")
    }

    private companion object {
        val COLORS = intArrayOf(
            R.color.profile_1, R.color.profile_2, R.color.profile_3,
            R.color.profile_4, R.color.profile_5, R.color.profile_6
        )
    }
}
