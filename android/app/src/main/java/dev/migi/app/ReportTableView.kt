package dev.migi.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.commonmark.ext.gfm.tables.TableCell
import kotlin.math.ceil

/** Size columns once per viewport width, keeping every row on the same grid. */
@SuppressLint("ViewConstructor") // Created only for a parsed table in ReportBody.
internal class ReportTableView(context: Context, table: ReportTable, text: Spanned, paragraphs: ReportParagraphs) : HorizontalScrollView(context) {
    private val grid = LinearLayout(context)
    private val line = context.dp(1)
    private val pad = context.dp(10)
    private val minimum = IntArray(table.rows.first().size)
    private val preferred = IntArray(minimum.size)
    private var measuredFor = -1

    init {
        isScrollbarFadingEnabled = false
        grid.orientation = LinearLayout.VERTICAL
        grid.background = roundedDrawable(MigiPalette.outline, context.dp(12).toFloat())
        grid.clipToOutline = true
        grid.setPadding(line, line, line, line)
        table.rows.forEachIndexed { index, cells ->
            val row = LinearLayout(context).apply { isBaselineAligned = false }
            val header = index == 0
            val color = when {
                header -> MigiPalette.surfaceBright
                index % 2 == 1 -> MigiPalette.surface
                else -> MigiPalette.surfaceHigh
            }
            cells.forEachIndexed { column, cell ->
                val from = text.getSpanStart(cell)
                val until = text.getSpanEnd(cell)
                val label = TextView(context).apply {
                    applyMigiText(14f, if (header) MigiPalette.primary else MigiPalette.text,
                        if (header) Typeface.BOLD else Typeface.NORMAL)
                    setBackgroundColor(color)
                    setPadding(pad, pad, pad, pad)
                    setTextIsSelectable(true)
                    setLineSpacing(0f, 1.15f)
                    isAccessibilityHeading = header
                    gravity = Gravity.CENTER_VERTICAL or when (cell.alignment) {
                        TableCell.Alignment.CENTER -> Gravity.CENTER_HORIZONTAL
                        TableCell.Alignment.RIGHT -> Gravity.END
                        else -> Gravity.START
                    }
                    this.text = text.subSequence(from, until)
                }
                paragraphs.watch(label)
                val natural = ceil(Layout.getDesiredWidth(label.text, label.paint)).toInt() + 2 * pad + line
                // An equation is indivisible. A long description can wrap within its column.
                val formula = text.getSpans(from, until, ReplacementSpan::class.java).maxOfOrNull {
                    it.getSize(label.paint, text, text.getSpanStart(it), text.getSpanEnd(it), null)
                } ?: 0
                val minWidth = maxOf(minOf(natural, context.dp(108)), formula + 2 * pad + line)
                minimum[column] = maxOf(minimum[column], minWidth)
                preferred[column] = maxOf(preferred[column], minWidth, minOf(natural, context.dp(320)))
                row.addView(label, LinearLayout.LayoutParams(0, -1).apply {
                    if (column > 0) marginStart = line
                })
            }
            grid.addView(row, LinearLayout.LayoutParams(-2, -2).apply {
                if (!header) topMargin = line
            })
        }
        addView(grid, LayoutParams(-2, -2))
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (width != measuredFor) {
            measuredFor = width
            val widths = tableColumnWidths(width - (minimum.size + 1) * line, minimum, preferred)
            for (i in 0 until grid.childCount) {
                val row = grid.getChildAt(i) as LinearLayout
                widths.forEachIndexed { index, size -> row.getChildAt(index).layoutParams.width = size }
                row.forceLayout()
            }
            grid.forceLayout()
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
