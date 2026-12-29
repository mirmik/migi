package dev.migi.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator

private fun Context.transferBar(onPrimary: Boolean = false) = LinearProgressIndicator(this).apply {
    trackThickness = dp(3)
    trackCornerRadius = dp(1)
    indicatorTrackGapSize = 0
    trackStopIndicatorSize = 0
    trackColor = if (onPrimary) 0x3007102F else MigiPalette.surfaceBright
    setIndicatorColor(if (onPrimary) MigiPalette.onPrimary else MigiPalette.primary)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    visibility = View.GONE
}

/** The bar fits inside the button so starting a download doesn't shift the list. */
internal class FileActionButton(context: Context, primary: Boolean) {
    private val progressIcon = if (primary) R.drawable.ic_nav_updates else R.drawable.ic_eye_small
    val button = context.materialActionButton(R.string.save_file, primary = primary).apply {
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        iconSize = context.dp(18)
        iconPadding = context.dp(6)
        iconTint = ColorStateList.valueOf(if (primary) MigiPalette.onPrimary else MigiPalette.primary)
    }
    private val bar = context.transferBar(onPrimary = primary)
    val view = FrameLayout(context).apply {
        addView(button, FrameLayout.LayoutParams(-1, -2))
        addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(context.dp(18), 0, context.dp(18), context.dp(8))
        })
    }

    fun bind(label: Int, percent: Int?) {
        button.isEnabled = percent == null
        if (percent == null) {
            button.icon = null
            button.setText(label)
            button.contentDescription = null
            bar.visibility = View.GONE
            return
        }
        val context = button.context
        val text = if (percent == 100) {
            button.icon = null
            context.getString(R.string.transfer_finishing)
        } else {
            if (button.icon == null) button.setIconResource(progressIcon)
            context.getString(R.string.download_percent, percent)
        }
        button.text = text
        button.contentDescription = context.getString(R.string.file_action_progress, context.getString(label), text)
        bar.progress = percent
        bar.visibility = View.VISIBLE
    }
}

internal class FileUploadProgress(private val context: Context) {
    private val name = TextView(context).apply {
        applyMigiText(14f)
        setText(R.string.file_uploading)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val status = TextView(context).apply {
        applyMigiText(14f, MigiPalette.primary, Typeface.BOLD)
        setPaddingRelative(context.dp(10), 0, 0, 0)
    }
    private val bar = context.transferBar()
    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(10), 0, 0)
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(name, LinearLayout.LayoutParams(0, -2, 1f))
            addView(status)
        }, LinearLayout.LayoutParams(-1, -2))
        addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(8) })
    }

    fun prepare(filename: String, position: Int, count: Int) {
        name.text = if (count == 1) filename else context.getString(R.string.files_uploading, position, count, filename)
        status.setText(R.string.transfer_preparing)
        bar.visibility = View.INVISIBLE
    }

    fun show(percent: Int) {
        status.text = if (percent == 100) context.getString(R.string.transfer_confirming)
            else context.getString(R.string.upload_percent, percent)
        bar.progress = percent
        bar.visibility = View.VISIBLE
    }
}
