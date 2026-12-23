package com.landrop.ui

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.landrop.R
import com.landrop.databinding.ItemFileBinding
import java.text.DecimalFormat

data class RoomFileItem(
    val id: String,
    val name: String,
    val size: Long,
    val subtitle: String = "",
    val canDownload: Boolean = false,
    val downloadEnabled: Boolean = true,
    val canOpen: Boolean = false,
    val canRemove: Boolean = false,
    val uri: Uri? = null,
    val mimeType: String = "application/octet-stream"
)

class FileAdapter(
    initialFiles: List<RoomFileItem>,
    private val onDownloadClick: (RoomFileItem) -> Unit,
    private val onOpenClick: (RoomFileItem) -> Unit,
    private val onRemoveClick: (RoomFileItem) -> Unit
) : ListAdapter<RoomFileItem, FileAdapter.FileViewHolder>(DIFF) {

    init { submitList(initialFiles.toList()) }

    fun updateList(newList: List<RoomFileItem>) {
        submitList(newList.toList())
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): FileViewHolder {
        val binding = ItemFileBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return FileViewHolder(binding)
    }

    override fun onBindViewHolder(holder: FileViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<RoomFileItem>() {
            override fun areItemsTheSame(old: RoomFileItem, new: RoomFileItem) = old.id == new.id
            override fun areContentsTheSame(old: RoomFileItem, new: RoomFileItem) = old == new
        }

        fun formatFileSize(size: Long): String {
            if (size <= 0) return "0 B"
            val units = arrayOf("B", "KB", "MB", "GB", "TB")
            val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt().coerceIn(0, units.lastIndex)
            val format = DecimalFormat("#,##0.#")
            return "${format.format(size / Math.pow(1024.0, digitGroups.toDouble()))} ${units[digitGroups]}"
        }
    }

    inner class FileViewHolder(private val binding: ItemFileBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(file: RoomFileItem) {
            val ctx = binding.root.context
            binding.tvFileName.text = file.name
            val sizeText = formatFileSize(file.size)
            binding.tvFileSize.text = if (file.subtitle.isNotBlank()) "$sizeText · ${file.subtitle}" else sizeText

            when {
                file.canDownload -> {
                    binding.btnDownloadFile.visibility = View.VISIBLE
                    binding.btnDownloadFile.text = ctx.getString(R.string.action_download)
                    binding.btnDownloadFile.isEnabled = file.downloadEnabled
                    binding.btnDownloadFile.setOnClickListener { onDownloadClick(file) }
                }
                file.canOpen -> {
                    binding.btnDownloadFile.visibility = View.VISIBLE
                    binding.btnDownloadFile.text = ctx.getString(R.string.action_open)
                    binding.btnDownloadFile.isEnabled = true
                    binding.btnDownloadFile.setOnClickListener { onOpenClick(file) }
                }
                else -> {
                    binding.btnDownloadFile.visibility = View.GONE
                    binding.btnDownloadFile.setOnClickListener(null)
                }
            }

            if (file.canRemove) {
                binding.btnRemoveFile.visibility = View.VISIBLE
                binding.btnRemoveFile.setOnClickListener { onRemoveClick(file) }
            } else {
                binding.btnRemoveFile.visibility = View.GONE
                binding.btnRemoveFile.setOnClickListener(null)
            }

            binding.root.setOnClickListener {
                when {
                    file.canDownload && file.downloadEnabled -> onDownloadClick(file)
                    file.canOpen -> onOpenClick(file)
                }
            }
        }
    }
}
