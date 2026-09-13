package com.example.plexsync


import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class AlphaAdapter(
    private val letters: List<String>,
    private val onPick: (String) -> Unit
) : RecyclerView.Adapter<AlphaAdapter.VH>() {

    inner class VH(parent: ViewGroup) : RecyclerView.ViewHolder(
        LayoutInflater.from(parent.context).inflate(R.layout.row_alpha_letter, parent, false)
    ) {
        val tv: TextView = itemView.findViewById(R.id.letter)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(parent)
    override fun getItemCount(): Int = letters.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val letter = letters[position]
        holder.tv.text = letter

        holder.itemView.setOnClickListener { onPick(letter) }

        holder.itemView.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN &&
                (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER)
            ) {
                holder.itemView.performClick()
                true
            } else false
        }
    }
}