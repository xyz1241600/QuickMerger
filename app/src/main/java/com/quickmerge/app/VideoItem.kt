package com.quickmerge.app

import android.net.Uri
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.quickmerge.app.databinding.ItemVideoBinding

data class VideoItem(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val durationMs: Long,
    val resolution: String
)

class VideoAdapter(
    private val onMoveUp: (Int) -> Unit,
    private val onMoveDown: (Int) -> Unit,
    private val onRemove: (Int) -> Unit
) : RecyclerView.Adapter<VideoAdapter.VideoViewHolder>() {

    private var items: List<VideoItem> = emptyList()

    fun submitList(list: List<VideoItem>) {
        items = list.toList()
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val binding = ItemVideoBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VideoViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        holder.bind(items[position], position, items.size)
    }

    inner class VideoViewHolder(private val binding: ItemVideoBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: VideoItem, pos: Int, total: Int) {
            binding.tvIndex.text = "${pos + 1}"
            binding.tvFileName.text = item.name
            binding.tvFileMeta.text =
                "${formatBytes(item.sizeBytes)} • ${formatMs(item.durationMs)} • ${item.resolution}"

            binding.btnMoveUp.isEnabled = pos > 0
            binding.btnMoveDown.isEnabled = pos < total - 1

            binding.btnMoveUp.setOnClickListener { onMoveUp(adapterPosition) }
            binding.btnMoveDown.setOnClickListener { onMoveDown(adapterPosition) }
            binding.btnRemove.setOnClickListener { onRemove(adapterPosition) }
        }
    }

    companion object {
        fun formatBytes(bytes: Long): String {
            if (bytes < 1024) return "$bytes B"
            val kb = bytes / 1024.0
            if (kb < 1024) return String.format("%.1f KB", kb)
            val mb = kb / 1024.0
            if (mb < 1024) return String.format("%.1f MB", mb)
            return String.format("%.2f GB", mb / 1024.0)
        }

        fun formatMs(ms: Long): String {
            val sec = (ms / 1000).coerceAtLeast(0)
            val m = sec / 60
            val s = sec % 60
            val h = m / 60
            return if (h > 0) String.format("%d:%02d:%02d", h, m % 60, s)
            else String.format("%02d:%02d", m, s)
        }
    }
}
