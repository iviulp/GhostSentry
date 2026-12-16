package com.zhuogui.firewall.ui.adapter

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.zhuogui.firewall.data.entity.ConnectionLog
import com.zhuogui.firewall.databinding.ItemConnectionBinding
import com.zhuogui.firewall.databinding.ItemConnectionGroupBinding
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

sealed class ConnectionListItem {
    data class GroupHeader(
        val groupKey: String,
        val displayName: String,
        val isIpGroup: Boolean,
        val count: Int,
        val isExpanded: Boolean,
        val allBlocked: Boolean
    ) : ConnectionListItem()

    data class ConnectionEntry(
        val log: ConnectionLog,
        val isIndented: Boolean
    ) : ConnectionListItem()
}

class GroupedConnectionAdapter(
    private val onGroupClick: (ConnectionListItem.GroupHeader) -> Unit,
    private val onGroupBlockToggle: (ConnectionListItem.GroupHeader) -> Unit,
    private val onBlock: (ConnectionLog) -> Unit,
    private val onUnblock: (ConnectionLog) -> Unit,
    private val onItemClick: (ConnectionLog) -> Unit,
    private var displayMode: String = "domain"
) : ListAdapter<ConnectionListItem, RecyclerView.ViewHolder>(DiffCallback) {

    companion object {
        private const val VIEW_TYPE_GROUP = 0
        private const val VIEW_TYPE_ITEM = 1
    }

    private val dateFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun setDisplayMode(mode: String) {
        if (displayMode != mode) {
            displayMode = mode
            notifyDataSetChanged()
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is ConnectionListItem.GroupHeader -> VIEW_TYPE_GROUP
            is ConnectionListItem.ConnectionEntry -> VIEW_TYPE_ITEM
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            VIEW_TYPE_GROUP -> {
                val binding = ItemConnectionGroupBinding.inflate(inflater, parent, false)
                GroupViewHolder(binding)
            }
            else -> {
                val binding = ItemConnectionBinding.inflate(inflater, parent, false)
                ItemViewHolder(binding)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ConnectionListItem.GroupHeader -> (holder as GroupViewHolder).bind(item)
            is ConnectionListItem.ConnectionEntry -> (holder as ItemViewHolder).bind(item)
        }
    }

    inner class GroupViewHolder(private val binding: ItemConnectionGroupBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(header: ConnectionListItem.GroupHeader) {
            binding.tvArrow.text = if (header.isExpanded) "▼" else "▶"
            binding.tvGroupTitle.text = header.displayName
            binding.tvGroupCount.text = "${header.count} 项"

            if (header.allBlocked) {
                binding.root.setBackgroundColor(0x187B1FA2.toInt())
                binding.btnGroupAction.text = "放行整组"
                binding.btnGroupAction.setTextColor(0xFF2E7D32.toInt())
                binding.btnGroupAction.backgroundTintList = ColorStateList.valueOf(0xFFE8F5E9.toInt())
            } else {
                binding.root.setBackgroundColor(0xFFF1F3F4.toInt())
                binding.btnGroupAction.text = "禁用整组"
                binding.btnGroupAction.setTextColor(0xFFC62828.toInt())
                binding.btnGroupAction.backgroundTintList = ColorStateList.valueOf(0xFFFFEBEE.toInt())
            }

            binding.root.setOnClickListener {
                onGroupClick(header)
            }
            binding.btnGroupAction.setOnClickListener {
                onGroupBlockToggle(header)
            }
        }
    }

    inner class ItemViewHolder(private val binding: ItemConnectionBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: ConnectionListItem.ConnectionEntry) {
            val log = entry.log
            val density = binding.root.resources.displayMetrics.density
            val startPad = if (entry.isIndented) (20 * density).toInt() else (12 * density).toInt()
            val vPad = (6 * density).toInt()
            binding.root.setPadding(startPad, vPad, (12 * density).toInt(), vPad)

            binding.tvAppName.text = log.appName
            binding.tvPackage.text = log.packageName

            val targetDisplay = when (displayMode) {
                "domain" -> log.destDomain ?: log.destIp
                "ip" -> log.destIp
                "all" -> {
                    if (log.destDomain != null) {
                        "${log.destDomain} → ${log.destIp}"
                    } else {
                        log.destIp
                    }
                }
                else -> log.destDomain ?: log.destIp
            }

            binding.tvTarget.text = if (log.destPort > 0) "$targetDisplay:${log.destPort}" else targetDisplay
            binding.tvTime.text = dateFormat.format(Date(log.timestamp))

            val statusColor = when (log.status) {
                "SUCCESS" -> 0xFF2E7D32.toInt()
                "FAILED" -> 0xFFD32F2F.toInt()
                "TIMEOUT" -> 0xFFF57C00.toInt()
                "BLOCKED" -> 0xFF7B1FA2.toInt()
                else -> 0xFF2E7D32.toInt()
            }
            binding.tvProtocol.text = "${log.protocol} (${log.status})"
            binding.tvProtocol.setTextColor(statusColor)

            if (log.blocked || log.status == "BLOCKED") {
                binding.root.setBackgroundColor(0x157B1FA2.toInt())
                binding.btnBlock.text = "放行"
                binding.btnBlock.setTextColor(0xFF2E7D32.toInt())
                binding.btnBlock.backgroundTintList = ColorStateList.valueOf(0xFFE8F5E9.toInt())
            } else {
                if (log.status == "FAILED" || log.status == "TIMEOUT") {
                    binding.root.setBackgroundColor(0x15D32F2F.toInt())
                } else {
                    binding.root.setBackgroundColor(0x00000000)
                }
                binding.btnBlock.text = "禁用"
                binding.btnBlock.setTextColor(0xFFC62828.toInt())
                binding.btnBlock.backgroundTintList = ColorStateList.valueOf(0xFFFFEBEE.toInt())
            }

            binding.btnBlock.setOnClickListener {
                if (log.blocked || log.status == "BLOCKED") {
                    onUnblock(log)
                } else {
                    onBlock(log)
                }
            }

            binding.root.setOnClickListener {
                onItemClick(log)
            }
        }
    }

    object DiffCallback : DiffUtil.ItemCallback<ConnectionListItem>() {
        override fun areItemsTheSame(oldItem: ConnectionListItem, newItem: ConnectionListItem): Boolean {
            return when {
                oldItem is ConnectionListItem.GroupHeader && newItem is ConnectionListItem.GroupHeader ->
                    oldItem.groupKey == newItem.groupKey && oldItem.isIpGroup == newItem.isIpGroup
                oldItem is ConnectionListItem.ConnectionEntry && newItem is ConnectionListItem.ConnectionEntry ->
                    oldItem.log.id == newItem.log.id &&
                            oldItem.log.destIp == newItem.log.destIp &&
                            oldItem.log.destDomain == newItem.log.destDomain
                else -> false
            }
        }

        override fun areContentsTheSame(oldItem: ConnectionListItem, newItem: ConnectionListItem): Boolean {
            return oldItem == newItem
        }
    }
}
