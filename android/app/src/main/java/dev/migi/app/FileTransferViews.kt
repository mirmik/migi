package dev.migi.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import com.google.android.material.button.MaterialButton

// Android's level-based drawables span 0..10,000.
private const val LEVEL_PER_PERCENT = 100

internal fun Context.fileActionButton(label: Int, primary: Boolean) =
    materialActionButton(label, primary = primary).apply {
        setPaddingRelative(dp(10), paddingTop, dp(10), paddingBottom)
        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
        iconPadding = dp(8)
        iconTint = ColorStateList.valueOf(if (primary) MigiPalette.onPrimary else MigiPalette.primary)
    }

internal fun MaterialButton.bindDownload(label: Int, percent: Int?) {
    isEnabled = percent == null
    if (percent == null) {
        icon = null
        setText(label)
        return
    }
    if (icon == null) setIconResource(R.drawable.file_transfer_ring)
    icon.level = percent * LEVEL_PER_PERCENT
    text = if (percent == 100) context.getString(R.string.transfer_finishing)
        else context.getString(R.string.file_action_progress, context.getString(label), percent)
}

internal class FileUploadProgress(private val context: Context) {
    private val name = TextView(context).apply {
        applyMigiText(14f)
        setText(R.string.file_uploading)
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }
    private val ring = requireNotNull(AppCompatResources.getDrawable(context, R.drawable.file_transfer_ring))
        .mutate().apply { setTint(MigiPalette.primary) }
    private val status = TextView(context).apply {
        applyMigiText(14f, MigiPalette.primary, Typeface.BOLD)
        setPaddingRelative(context.dp(10), 0, 0, 0)
        compoundDrawablePadding = context.dp(6)
    }
    val view = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, context.dp(12), 0, 0)
        addView(name, LinearLayout.LayoutParams(0, -2, 1f))
        addView(status)
    }

    fun prepare(filename: String, position: Int, count: Int) {
        name.text = if (count == 1) filename else context.getString(R.string.files_uploading, position, count, filename)
        status.setCompoundDrawablesRelative(null, null, null, null)
        status.setText(R.string.transfer_preparing)
    }

    fun show(percent: Int) {
        if (percent == 0) status.setCompoundDrawablesRelativeWithIntrinsicBounds(ring, null, null, null)
        ring.level = percent * LEVEL_PER_PERCENT
        status.text = if (percent == 100) context.getString(R.string.transfer_confirming)
            else context.getString(R.string.upload_percent, percent)
    }
}
