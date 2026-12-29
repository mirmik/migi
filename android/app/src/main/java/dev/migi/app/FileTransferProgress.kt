package dev.migi.app

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

internal class FileTransferProgress(private val host: LinearLayout, private val uploading: Boolean) : Runnable {
    private val context = host.context
    private val title = TextView(context).apply {
        applyMigiText(14f)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    private val bar = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal)
    private val details = TextView(context).apply { applyMigiText(13f, MigiPalette.muted) }
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(title)
        addView(bar)
        addView(details)
    }
    @Volatile private var name = ""
    @Volatile var prepared = 0L
    @Volatile private var total = 0L
    private var descriptor: ParcelFileDescriptor? = null

    init {
        host.addView(row)
        row.post(this)
    }

    fun prepare(filename: String) {
        prepared = 0
        total = 0
        name = filename
    }

    fun <T> transfer(filename: String, fd: ParcelFileDescriptor, size: Long, block: () -> T): T {
        synchronized(this) {
            name = filename
            total = size
            descriptor = fd
        }
        try {
            return block()
        } finally {
            synchronized(this) { descriptor = null }
        }
    }

    // Native QUIC uses dup(), so both descriptors share the sequential file offset.
    // SEEK_CUR with zero displacement leaves it intact. Stop sampling before close.
    @Synchronized override fun run() {
        val fd = descriptor
        val size = total
        title.text = name
        val bytes = fd?.let {
            runCatching { Os.lseek(it.fileDescriptor, 0L, OsConstants.SEEK_CUR) }.getOrNull()
        }
        bar.isIndeterminate = bytes == null || bytes >= size
        details.text = when {
            size == 0L -> context.getString(R.string.transfer_preparing, formatFileSize(prepared))
            fd == null -> context.getString(R.string.transfer_finishing)
            bytes == null -> context.getString(if (uploading) R.string.file_uploading else R.string.file_downloading)
            bytes >= size -> context.getString(if (uploading) R.string.transfer_waiting else R.string.transfer_finishing)
            else -> {
                val percent = (bytes * 100 / size).toInt()
                bar.progress = percent
                context.getString(if (uploading) R.string.transfer_upload else R.string.transfer_download,
                    percent, formatFileSize(bytes), formatFileSize(size))
            }
        }
        row.postDelayed(this, 200)
    }

    fun finish() {
        row.removeCallbacks(this)
        host.removeView(row)
    }
}
