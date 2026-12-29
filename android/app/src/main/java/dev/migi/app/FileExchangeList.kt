package dev.migi.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

internal enum class FilePreview(val label: Int, val openingLabel: Int, val openedLabel: Int) {
    GLB(R.string.open_glb_file, R.string.opening_glb_file, R.string.glb_file_opened),
    PDF(R.string.open_pdf_file, R.string.opening_pdf_file, R.string.pdf_file_opened),
    IMAGE(R.string.open_image_file, R.string.opening_image_file, R.string.image_file_opened),
    AUDIO(R.string.play_audio_file, R.string.opening_audio_file, R.string.video_file_opened),
    VIDEO(R.string.play_video_file, R.string.opening_video_file, R.string.video_file_opened),
    HTML(R.string.open_html_file, R.string.opening_html_file, R.string.html_file_opened);

    companion object {
        fun forFile(file: SharedFile): FilePreview? = when {
            file.isViewableGlb() -> GLB
            file.isViewablePdf() -> PDF
            file.isViewableImage() -> IMAGE
            file.isPlayableAudio() -> AUDIO
            file.isViewableMp4() -> VIDEO
            file.isViewableHTML() -> HTML
            else -> null
        }
    }
}

/** The upload form scrolls with the files. Only rows near the viewport own views. */
@SuppressLint("ViewConstructor") // Created by MainActivity with its upload form and file actions.
internal class FileExchangeList(
    context: Context,
    header: LinearLayout,
    padding: Int,
    private val open: (SharedFile, FilePreview) -> Unit,
    private val save: (SharedFile) -> Unit,
) : RecyclerView(context), AutoCloseable {
    private val thumbnails = FileThumbnailLoader(context)
    private var pageVisible = false
    private val downloads = mutableMapOf<String, MutableList<FileTransferProgress>>()
    private val opening = mutableSetOf<SharedFile>()
    private val expiry = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withZone(ZoneId.systemDefault())
    private val status = TextView(context).apply {
        applyMigiText(14f, MigiPalette.muted)
        setText(R.string.files_loading)
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, 0, 0, context.dp(14))
    }

    private val rows = object : ListAdapter<SharedFile, FileRow>(FileDiff) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = FileRow()
        override fun onBindViewHolder(holder: FileRow, position: Int) = holder.bind(getItem(position))
        override fun onViewAttachedToWindow(holder: FileRow) = holder.attachThumbnail()
        override fun onViewDetachedFromWindow(holder: FileRow) = thumbnails.unbind(holder.thumbnail)
    }

    init {
        layoutManager = LinearLayoutManager(context)
        setHasFixedSize(true)
        setPadding(padding, 0, padding, context.dp(36))
        clipToPadding = false
        itemAnimator = null
        header.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        header.addView(status, LinearLayout.LayoutParams(-1, -2))
        val form = object : Adapter<ViewHolder>() {
            override fun getItemCount() = 1
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = object : ViewHolder(header) {}
            override fun onBindViewHolder(holder: ViewHolder, position: Int) = Unit
        }
        adapter = ConcatAdapter(form, rows)
    }

    fun startDownload(file: SharedFile): FileTransferProgress {
        val progress = FileTransferProgress(context, uploading = false) { finished ->
            val active = downloads[file.id]
            if (active != null && active.remove(finished) && active.isEmpty()) downloads.remove(file.id)
        }
        downloads.getOrPut(file.id) { mutableListOf() }.add(progress)
        val index = rows.currentList.indexOfFirst { it.id == file.id }
        if (index >= 0) rows.notifyItemChanged(index)
        return progress
    }

    fun submit(files: List<SharedFile>) {
        thumbnails.retryFailed()
        status.visibility = if (files.isEmpty()) VISIBLE else GONE
        if (files.isEmpty()) status.setText(R.string.files_empty)
        rows.submitList(files)
    }

    fun showError(message: String) {
        status.text = message
        status.visibility = VISIBLE
    }

    fun reset() {
        opening.clear()
        downloads.clear()
        rows.submitList(null)
        status.setText(R.string.files_loading)
        status.visibility = VISIBLE
        scrollToPosition(0)
    }

    // Completion belongs to the file, even if its old button now represents another row.
    fun finishOpening(file: SharedFile): Boolean {
        if (!opening.remove(file)) return false
        val index = rows.currentList.indexOf(file)
        if (index >= 0) rows.notifyItemChanged(index)
        return true
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        pageVisible = isVisible
        thumbnails.setActive(pageVisible && scrollState != SCROLL_STATE_SETTLING)
    }

    override fun onScrollStateChanged(state: Int) {
        super.onScrollStateChanged(state)
        // A fling can pass dozens of rows before either network slot is free.
        // Cached bitmaps still bind immediately as rows enter the viewport.
        thumbnails.setActive(pageVisible && state != SCROLL_STATE_SETTLING)
    }

    override fun close() = thumbnails.close()

    private inner class FileRow : ViewHolder(LinearLayout(context)) {
        private lateinit var file: SharedFile
        private var preview: FilePreview? = null
        val thumbnail = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            background = roundedDrawable(MigiPalette.surfaceHigh, context.dp(12).toFloat())
            val pad = context.dp(4)
            setPadding(pad, pad, pad, pad)
        }
        private val summary = TextView(context).apply {
            applyMigiText(15f, weight = Typeface.BOLD)
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
        }
        private val details = TextView(context).apply { applyMigiText(12f, MigiPalette.muted) }
        private val transfers = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        private val viewButton = context.materialActionButton(R.string.open_image_file, primary = false)
        private val saveButton = context.materialActionButton(R.string.save_file, primary = true)

        init {
            val content = (itemView as LinearLayout).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedDrawable(MigiPalette.surface, context.dp(20).toFloat(), MigiPalette.outline, context.dp(1))
                layoutParams = RecyclerView.LayoutParams(-1, -2).apply { bottomMargin = context.dp(10) }
                val pad = context.dp(18)
                setPadding(pad, context.dp(17), pad, pad)
            }
            content.addView(LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(thumbnail, LinearLayout.LayoutParams(context.dp(100), context.dp(128)).apply {
                    marginEnd = context.dp(14)
                })
                addView(summary, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2))
            content.addView(details, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
            content.addView(transfers, LinearLayout.LayoutParams(-1, -2))
            content.addView(LinearLayout(context).apply {
                addView(viewButton, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = context.dp(10) })
                addView(saveButton, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(14) })
            saveButton.setOnClickListener { save(file) }
            thumbnail.setOnClickListener { if (viewButton.isEnabled) viewButton.performClick() }
            viewButton.setOnClickListener {
                val kind = preview ?: return@setOnClickListener
                if (opening.add(file)) {
                    viewButton.isEnabled = false
                    viewButton.setText(kind.openingLabel)
                    open(file, kind)
                }
            }
        }

        fun bind(item: SharedFile) {
            file = item
            transfers.removeAllViews()
            downloads[file.id]?.forEach { it.attachTo(transfers) }
            val kind = FilePreview.forFile(item)
            preview = kind
            val image = kind == FilePreview.IMAGE
            thumbnail.visibility = if (image) VISIBLE else GONE
            details.visibility = thumbnail.visibility
            val size = formatFileSize(file.size)
            if (image) {
                thumbnail.contentDescription = context.getString(R.string.file_thumbnail, file.name)
                summary.text = context.getString(R.string.file_thumbnail_summary, file.name, size)
                details.text = context.getString(R.string.file_thumbnail_details, file.source, expiry.format(file.expiresAt))
            } else {
                summary.text = context.getString(R.string.file_summary, file.name, size, file.source, file.expiresAt.toString())
            }
            viewButton.visibility = if (kind == null) GONE else VISIBLE
            if (kind != null) {
                viewButton.isEnabled = file !in opening
                viewButton.setText(if (viewButton.isEnabled) kind.label else kind.openingLabel)
            }
            if (itemView.isAttachedToWindow) attachThumbnail()
        }

        fun attachThumbnail() {
            if (preview == FilePreview.IMAGE) thumbnails.bind(thumbnail, file)
            else thumbnails.unbind(thumbnail)
        }
    }

    private object FileDiff : DiffUtil.ItemCallback<SharedFile>() {
        override fun areItemsTheSame(old: SharedFile, new: SharedFile) = old.id == new.id
        override fun areContentsTheSame(old: SharedFile, new: SharedFile) = old == new
    }
}
