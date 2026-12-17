package dev.migi.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.ReplacementSpan
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import dev.migi.documents.FormulaRenderer
import dev.migi.documents.FormulaRenderer.ReportFormula
import io.noties.markwon.Markwon
import io.noties.markwon.core.spans.CodeBlockSpan
import io.noties.markwon.core.spans.CodeSpan
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future

internal data class LocatedEquation(val start: Int, val equation: Equation) {
    val end get() = start + equation.source.length
}

internal class FormattedReport(
    val text: CharSequence,
    val math: List<LocatedEquation> = emptyList(),
    val tables: List<ReportTable> = emptyList(),
)

internal fun Markwon.formatReport(source: String): FormattedReport {
    if (source.length > ReportMath.MAX_REPORT_LENGTH) return FormattedReport(source)
    return runCatching {
        val masked = ReportMath.protect(source)
        if (masked.markdown.count { it == '|' } > ReportTable.MAX_SEPARATORS) return FormattedReport(source)
        val rendered = toMarkdown(masked.markdown)
        if (rendered.isBlank()) return FormattedReport(source)
        val text = SpannableStringBuilder(rendered)
        text.getSpans(0, text.length, ClickableSpan::class.java).forEach { text.removeSpan(it) }
        val math = mutableListOf<LocatedEquation>()
        if (masked.equations.isNotEmpty()) {
            val seen = mutableSetOf<Char>()
            var offset = 0
            rendered.forEachIndexed { index, c ->
                val equation = masked.equations[c] ?: return@forEachIndexed
                // Markdown character references can decode to a marker too.
                if (!seen.add(c)) return FormattedReport(source)
                val start = index + offset
                text.replace(start, start + 1, equation.source)
                offset += equation.source.length - 1
                if (rendered.getSpans(index, index + 1, CodeSpan::class.java).isEmpty() &&
                    rendered.getSpans(index, index + 1, CodeBlockSpan::class.java).isEmpty()) {
                    math.add(LocatedEquation(start, equation))
                }
            }
        }
        val tables = text.getSpans(0, text.length, ReportTable::class.java).toList()
        FormattedReport(text, math, tables)
    }.getOrElse { FormattedReport(source) }
}

/** Only an opened report typesets math. Keep the underlying TeX for selection and fallback. */
internal class ReportBody(context: Context, eventID: Long) : LinearLayout(context) {
    private val paragraphs = ReportParagraphs(eventID)
    private var subscription: AutoCloseable? = null

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        subscription = ReportSpeech.observe(paragraphs::update)
    }

    override fun onDetachedFromWindow() {
        subscription?.close()
        subscription = null
        super.onDetachedFromWindow()
    }

    private fun paragraph(value: CharSequence) = TextView(context).apply {
        applyMigiText(16f)
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.25f)
        text = value
    }

    private val plain = paragraph("")
    private var job: Future<*>? = null
    private var formatted = FormattedReport("")
    private var images: Map<Equation, ReportFormula> = emptyMap()
    private var sourceVisible = false

    init {
        orientation = VERTICAL
        setPadding(0, context.dp(20), 0, context.dp(20))
        addView(plain)
        addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && images.isNotEmpty() && !sourceVisible) rebuild()
        }
    }

    fun status(message: String) { plain.text = message }

    fun show(source: String, report: FormattedReport, toggle: TextView, worker: ExecutorService) {
        formatted = report
        paragraphs.bind(report.text)
        plain.text = source
        rebuild()
        if (report.text.toString() != source || report.math.isNotEmpty() || report.tables.isNotEmpty()) {
            toggle.visibility = VISIBLE
            toggle.setOnClickListener {
                sourceVisible = !sourceVisible
                toggle.setText(if (sourceVisible) R.string.report_read else R.string.report_source)
                rebuild()
            }
        }
        if (report.math.isEmpty()) return
        val size = plain.textSize
        val app = context.applicationContext
        job = worker.submit {
            val result = mutableMapOf<Equation, ReportFormula>()
            var pixels = 3_000_000 // 12 MB of ARGB per open report, including display equations.
            for (eq in report.math.map { it.equation }.distinct()) {
                if (Thread.currentThread().isInterrupted) return@submit
                if (pixels <= 0) break
                val formula = runCatching {
                    val scale = if (eq.display) 1.16f else 1f
                    FormulaRenderer.renderForReport(app, eq.latex, size * scale, MigiPalette.text, pixels)
                }.getOrNull() ?: continue
                pixels -= formula.bitmap.width * formula.bitmap.height
                result[eq] = formula
            }
            if (result.isNotEmpty()) post {
                if (job == null) return@post
                images = result
                if (!sourceVisible && width > 0) rebuild()
            }
        }
    }

    fun cancel() {
        job?.cancel(true)
        job = null
    }

    private fun rebuild() {
        paragraphs.resetViews()
        buildViews()
        paragraphs.update()
    }

    private fun buildViews() {
        removeAllViews()
        if (sourceVisible) {
            addView(plain)
            return
        }
        if (images.isEmpty() && formatted.tables.isEmpty()) {
            addView(paragraph(formatted.text).also(paragraphs::watch))
            return
        }
        val text = SpannableStringBuilder(formatted.text)
        data class Block(val start: Int, val end: Int, val view: View)
        val blocks = mutableListOf<Block>()
        for (item in formatted.math) {
            val image = images[item.equation] ?: continue
            if ((!item.equation.display && image.bitmap.width <= width) ||
                text.getSpans(item.start, item.end, ReportTable.Cell::class.java).isNotEmpty()) {
                text.setSpan(InlineEquation(image), item.start, item.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                continue
            }
            val equation = HorizontalScrollView(context).apply {
                isFillViewport = true
                isScrollbarFadingEnabled = false
                val pad = context.dp(12)
                addView(ImageView(context).apply {
                    scaleType = ImageView.ScaleType.CENTER
                    // Keep the scroll indicator clear of descenders and lower limits.
                    setPadding(0, pad, 0, pad)
                    setImageBitmap(image.bitmap)
                    contentDescription = item.equation.latex
                    paragraphs.watchEquation(this, text, item.start)
                })
            }
            blocks.add(Block(item.start, item.end, equation))
        }
        for (table in formatted.tables) {
            val view = ReportTableView(context, table, text, paragraphs)
            blocks.add(Block(text.getSpanStart(table), text.getSpanEnd(table), view))
        }
        var from = 0
        fun appendText(until: Int) {
            val part = text.subSequence(from, until).trim('\n')
            if (part.isNotBlank()) addView(paragraph(part).also(paragraphs::watch))
        }
        for (block in blocks.sortedBy { it.start }) {
            appendText(block.start)
            addView(block.view, LayoutParams(-1, -2).apply {
                if (block.view is ReportTableView) {
                    if (block.start > 0) topMargin = context.dp(14)
                    if (block.end < text.length) bottomMargin = context.dp(14)
                }
            })
            from = block.end
        }
        appendText(text.length)
    }
}

private class InlineEquation(private val image: ReportFormula) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        if (fm != null) {
            paint.getFontMetricsInt(fm)
            fm.ascent = minOf(fm.ascent, -image.baseline)
            fm.descent = maxOf(fm.descent, image.bitmap.height - image.baseline)
            fm.top = minOf(fm.top, fm.ascent)
            fm.bottom = maxOf(fm.bottom, fm.descent)
        }
        return image.bitmap.width
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float,
                      top: Int, y: Int, bottom: Int, paint: Paint) {
        canvas.drawBitmap(image.bitmap, x, (y - image.baseline).toFloat(), null)
    }
}
