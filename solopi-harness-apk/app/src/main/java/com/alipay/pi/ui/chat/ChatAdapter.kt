package com.alipay.pi.ui.chat

import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.alipay.pi.R
import com.alipay.pi.data.model.ChatMessage
import com.alipay.pi.databinding.ItemChatMessageBinding

class ChatAdapter : ListAdapter<ChatMessage, ChatAdapter.MessageViewHolder>(DiffCallback) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MessageViewHolder {
        val binding = ItemChatMessageBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return MessageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: MessageViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    class MessageViewHolder(private val binding: ItemChatMessageBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(message: ChatMessage) {
            when (message.role) {
                "user" -> {
                    binding.tvRole.text = "你"
                    binding.root.gravity = Gravity.END
                    binding.tvContent.backgroundTintList =
                        ContextCompat.getColorStateList(binding.root.context, R.color.bubble_user)
                }
                "tool" -> {
                    binding.tvRole.text = "工具"
                    binding.root.gravity = Gravity.START
                    binding.tvContent.backgroundTintList =
                        ContextCompat.getColorStateList(binding.root.context, R.color.bubble_assistant)
                }
                else -> {
                    binding.tvRole.text = "SoloPi"
                    binding.root.gravity = Gravity.START
                    binding.tvContent.backgroundTintList =
                        ContextCompat.getColorStateList(binding.root.context, R.color.bubble_assistant)
                }
            }
            binding.tvContent.text = message.content
        }
    }

    private object DiffCallback : DiffUtil.ItemCallback<ChatMessage>() {
        override fun areItemsTheSame(oldItem: ChatMessage, newItem: ChatMessage) =
            oldItem.timestamp == newItem.timestamp && oldItem.role == newItem.role

        override fun areContentsTheSame(oldItem: ChatMessage, newItem: ChatMessage) =
            oldItem == newItem
    }
}
