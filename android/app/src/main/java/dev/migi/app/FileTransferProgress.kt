package dev.migi.app

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.widget.LinearLayout
import android.graphics.Typeface
import android.view.Gravity
import android.view.ViewGroup
import com.google.android.material.progressindicator.LinearProgressIndicator
import android.widget.TextView

internal class FileTransferProgress(
    private val context: Context,
    private val uploading: Boolean,
    private val onFinish: (FileTransferProgress) -> Unit = {},
) : Runnable {
    private val title = TextView(context).apply {
        applyMigiText(15f, weight = Typeface.BOLD)
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    private val percentage = TextView(context).apply {
        applyMigiText(14f, MigiPalette.primary, Typeface.BOLD)
        setPaddingRelative(context.dp(10), 0, 0, 0)
    }
    private val bar = LinearProgressIndicator(context).apply {
        trackThickness = context.dp(4)
        trackCornerRadius = context.dp(2)
        trackColor = MigiPalette.surfaceBright
        setIndicatorColor(MigiPalette.primary)
    }
    private val details = TextView(context).apply { applyMigiText(12f, MigiPalette.muted) }
    private val row = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(12), 0, 0)
        if (uploading) addView(title)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(details, LinearLayout.LayoutParams(0, -2, 1f))
            addView(percentage)
        }, LinearLayout.LayoutParams(-1, -2))
        addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(10) })
    }
    @Volatile private var name = ""
    @Volatile var prepared = 0L
    @Volatile private var total = 0L
    private var descriptor: ParcelFileDescriptor? = null

    fun attachTo(host: LinearLayout) {
        (row.parent as? ViewGroup)?.removeView(row)
        host.addView(row, LinearLayout.LayoutParams(-1, -2))
        run()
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
        row.removeCallbacks(this)
        val fd = descriptor
        val size = total
        title.text = name
        val bytes = fd?.let {
            runCatching { Os.lseek(it.fileDescriptor, 0L, OsConstants.SEEK_CUR) }.getOrNull()
        }
        val percent = bytes?.takeIf { it < size }?.let { (it * 100 / size).toInt() }
        percentage.text = percent?.let { "$it%" }.orEmpty()
        bar.isIndeterminate = percent == null
        details.text = when {
            size == 0L -> context.getString(R.string.transfer_preparing, formatFileSize(prepared))
            fd == null -> context.getString(R.string.transfer_finishing)
            bytes == null -> context.getString(if (uploading) R.string.file_uploading else R.string.file_downloading)
            bytes >= size -> context.getString(if (uploading) R.string.transfer_waiting else R.string.transfer_finishing)
            else -> {
                bar.progress = requireNotNull(percent)
                context.getString(if (uploading) R.string.transfer_upload else R.string.transfer_download,
                    formatFileSize(bytes), formatFileSize(size))
            }
        }
        if (row.parent != null) row.postDelayed(this, 200)
    }

    fun finish() {
        row.removeCallbacks(this)
        (row.parent as? ViewGroup)?.removeView(row)
        onFinish(this)
    }
}
