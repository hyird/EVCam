package io.github.hyird.evcam.ui.playback

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import io.github.hyird.evcam.databinding.ItemVideoBinding
import io.github.hyird.evcam.databinding.ItemVideoDateBinding

internal class VideoPlaybackAdapter(
    private val onItemClick: (VideoGroup) -> Unit,
    private val onThumbnailNeeded: (VideoGroup, (Bitmap) -> Unit) -> (() -> Unit)?,
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<PlaybackRow> = emptyList()

    class VideoVH(val binding: ItemVideoBinding) : RecyclerView.ViewHolder(binding.root) {
        var bound: VideoGroup? = null
        var cancelRequest: (() -> Unit)? = null
    }
    class DateVH(val binding: ItemVideoDateBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int = when (rows[position]) {
        is DateHeader -> VIEW_TYPE_DATE
        is VideoGroup -> VIEW_TYPE_VIDEO
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_DATE) {
            DateVH(ItemVideoDateBinding.inflate(inflater, parent, false))
        } else {
            VideoVH(ItemVideoBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is DateHeader -> (holder as DateVH).binding.videoDateTitle.text = row.label
            is VideoGroup -> bindVideo(holder as VideoVH, row)
        }
    }

    override fun getItemCount() = rows.size

    fun getSpanSize(position: Int): Int = if (rows.getOrNull(position) is DateHeader) SPAN_COUNT else 1

    fun clear() {
        val oldSize = rows.size
        rows = emptyList()
        if (oldSize > 0) notifyItemRangeRemoved(0, oldSize)
    }

    fun replaceAll(next: PlaybackRows, refresh: Boolean) {
        if (!refresh && rows === next.items) return
        rows = next.items
        notifyDataSetChanged()
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is VideoVH) {
            holder.cancelRequest?.invoke()
            holder.cancelRequest = null
            holder.bound = null
            holder.binding.root.setOnClickListener(null)
            holder.binding.videoThumbnail.setImageDrawable(null)
        }
    }

    private fun bindVideo(holder: VideoVH, group: VideoGroup) {
        holder.binding.videoTime.text = group.displayTime
        holder.binding.videoPlayIcon.visibility = if (group.isPhoto) View.GONE else View.VISIBLE
        holder.binding.videoLocked.visibility = if (group.entry.locked) View.VISIBLE else View.GONE
        holder.cancelRequest?.invoke()
        holder.bound = group
        holder.binding.videoThumbnail.setImageDrawable(null)
        holder.cancelRequest = onThumbnailNeeded(group) { bitmap ->
            if (holder.bound === group) holder.binding.videoThumbnail.setImageBitmap(bitmap)
        }
        holder.binding.root.setOnClickListener { onItemClick(group) }
    }

    private companion object {
        const val VIEW_TYPE_DATE = 0
        const val VIEW_TYPE_VIDEO = 1
        const val SPAN_COUNT = 4
    }
}
