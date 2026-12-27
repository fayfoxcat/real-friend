package com.realcheck.wechat

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.realcheck.wechat.checker.CheckRecord

class DeletedFriendAdapter(
    private val onCopyItem: (CheckRecord) -> Unit
) : ListAdapter<CheckRecord, DeletedFriendAdapter.Holder>(DIFF) {

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val tvMonogram: TextView = view.findViewById(R.id.tvMonogram)
        val tvFriendName: TextView = view.findViewById(R.id.tvFriendName)
        val tvFriendSub: TextView = view.findViewById(R.id.tvFriendSub)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_deleted_friend, parent, false)
        return Holder(v)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val rec = getItem(position)
        val firstChar = rec.displayName.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
        holder.tvMonogram.text = firstChar
        holder.tvFriendName.text = rec.displayName
        holder.tvFriendSub.text = buildString {
            if (rec.wechatId.isNotEmpty()) append("微信号: ").append(rec.wechatId).append(" · ")
            append(rec.checkedAt)
        }
        holder.itemView.setOnClickListener { onCopyItem(rec) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<CheckRecord>() {
            override fun areItemsTheSame(oldItem: CheckRecord, newItem: CheckRecord): Boolean =
                oldItem.friendId == newItem.friendId && oldItem.checkedAt == newItem.checkedAt

            override fun areContentsTheSame(oldItem: CheckRecord, newItem: CheckRecord): Boolean =
                oldItem == newItem
        }
    }
}
