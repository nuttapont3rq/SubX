package com.subx.subtitletool.ui.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.subx.subtitletool.core.model.SubtitleCue
import com.subx.subtitletool.data.srt.SrtCodec
import com.subx.subtitletool.databinding.ItemCuePreviewBinding

class CuePreviewAdapter : ListAdapter<SubtitleCue, CuePreviewAdapter.CueVH>(DIFF) {

    class CueVH(val binding: ItemCuePreviewBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): CueVH {
        val binding = ItemCuePreviewBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return CueVH(binding)
    }

    override fun onBindViewHolder(holder: CueVH, position: Int) {
        val item = getItem(position)
        val timeRange = "#${item.index}  ${SrtCodec.formatTimestamp(item.startMs)} → ${SrtCodec.formatTimestamp(item.endMs)}"
        holder.binding.tvCueTime.text = timeRange
        holder.binding.tvCueOriginal.text = item.originalText
        if (item.translatedText.isBlank()) {
            holder.binding.tvCueTranslated.visibility = View.GONE
        } else {
            holder.binding.tvCueTranslated.visibility = View.VISIBLE
            holder.binding.tvCueTranslated.text = item.translatedText
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<SubtitleCue>() {
            override fun areItemsTheSame(oldItem: SubtitleCue, newItem: SubtitleCue): Boolean =
                oldItem.index == newItem.index

            override fun areContentsTheSame(oldItem: SubtitleCue, newItem: SubtitleCue): Boolean =
                oldItem == newItem
        }
    }
}
