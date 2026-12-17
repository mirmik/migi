package dev.migi.app

import android.annotation.SuppressLint
import android.text.Spannable
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.ImageView
import android.widget.TextView
import io.noties.markwon.AbstractMarkwonPlugin
import io.noties.markwon.MarkwonSpansFactory
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Paragraph
import kotlin.math.abs

// Markwon copies these markers into the individual selectable views, even
// when display math or a table divides the rendered document into pieces.
internal class ReportParagraph(val placeholder: Boolean = false)

internal class ReportParagraphPlugin : AbstractMarkwonPlugin() {
    override fun configureSpansFactory(builder: MarkwonSpansFactory.Builder) {
        builder.appendFactory(Paragraph::class.java) { _, _ -> ReportParagraph() }
        builder.appendFactory(Heading::class.java) { _, _ -> ReportParagraph() }
        builder.appendFactory(FencedCodeBlock::class.java) { _, _ -> ReportParagraph(true) }
        builder.appendFactory(IndentedCodeBlock::class.java) { _, _ -> ReportParagraph(true) }
    }
}

private val skipped = Regex("""https?://\S+|\b[0-9a-f]{24,}\b|(?:[~.]?/|[a-z]:\\)[^\s]{30,}|~~.+?~~""", RegexOption.IGNORE_CASE)

internal fun hasSpeech(value: String): Boolean =
    skipped.replace(value, " ").any { it.isLetterOrDigit() } ||
        value.contains('$') || value.contains("\\(") || value.contains("\\[")

// Do not guess positions if the Markdown parsers disagree on block count.
internal fun speechBlockNumbers(readable: List<Boolean>, count: Int): List<Int> {
    if (count == readable.size) return List(count) { it + 1 }
    if (readable.count { it } != count) return emptyList()
    var next = 0
    return readable.map { if (it) ++next else 0 }
}

internal class ReportParagraphs(private val eventID: Long) {
    private var markers = emptyList<ReportParagraph>()
    private var readable = emptyList<Boolean>()
    private var numbers = emptyMap<ReportParagraph, Int>()
    private val highlights = mutableListOf<Pair<Spannable, BackgroundColorSpan>>()
    private val labels = mutableListOf<TextView>()
    private val equations = mutableMapOf<ImageView, ReportParagraph>()
    private var selected = 0
    private var count = 0

    fun bind(value: CharSequence) {
        val text = value as? Spanned ?: return
        markers = text.getSpans(0, text.length, ReportParagraph::class.java).sortedBy(text::getSpanStart)
        val plain = text.toString()
        readable = markers.map {
            it.placeholder || hasSpeech(plain.substring(text.getSpanStart(it), text.getSpanEnd(it)))
        }
        count = 0
    }

    private fun active() = ReportSpeech.current?.takeIf {
        it.eventID == eventID && !it.radio && it.service != null && !it.stale()
    }

    fun resetViews() {
        clearHighlight()
        labels.clear()
        equations.clear()
    }

    private fun clearHighlight() {
        highlights.forEach { (text, span) -> text.removeSpan(span) }
        highlights.clear()
        equations.keys.forEach {
            it.background = null
            it.isClickable = false
        }
        selected = 0
    }

    fun watchEquation(image: ImageView, text: Spanned, offset: Int) {
        val marker = text.getSpans(offset, offset + 1, ReportParagraph::class.java).firstOrNull() ?: return
        equations[image] = marker
        image.setOnClickListener {
            val number = numbers[marker] ?: return@setOnClickListener
            if (number > 0) active()?.service?.seekParagraph(number)
        }
        image.isClickable = false
    }

    fun update() {
        val run = active()
        val total = run?.paragraphs?.last() ?: 0
        if (total != count) {
            count = total
            numbers = markers.zip(speechBlockNumbers(readable, count)).toMap()
        }
        val current = run?.let { it.paragraphs[it.index] } ?: 0
        if (selected == current) return
        clearHighlight()
        if (current == 0) return
        selected = current
        for ((image, marker) in equations) {
            image.isClickable = (numbers[marker] ?: 0) > 0
            if (numbers[marker] == current) image.setBackgroundColor(0x454F82FF)
        }
        for (label in labels) {
            val text = label.text as? Spannable ?: continue
            for (marker in text.getSpans(0, text.length, ReportParagraph::class.java)) {
                if (numbers[marker] != current) continue
                val highlight = BackgroundColorSpan(0x454F82FF)
                text.setSpan(highlight, text.getSpanStart(marker), text.getSpanEnd(marker),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                highlights.add(text to highlight)
            }
        }
    }

    // Observe taps without consuming events. TextView still owns long press,
    // copy, selection handles and the scroll parent's gesture cancellation.
    @SuppressLint("ClickableViewAccessibility")
    fun watch(label: TextView) {
        labels.add(label)
        val slop = ViewConfiguration.get(label.context).scaledTouchSlop
        var downX = 0f
        var downY = 0f
        var candidate: SpeechRun? = null
        label.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    candidate = if (label.hasSelection()) null else active()
                }
                MotionEvent.ACTION_MOVE -> if (abs(event.x - downX) > slop || abs(event.y - downY) > slop) {
                    candidate = null
                }
                MotionEvent.ACTION_UP -> {
                    val run = candidate
                    candidate = null
                    if (run != null && active() === run && !label.hasSelection() &&
                        abs(event.x - downX) <= slop && abs(event.y - downY) <= slop &&
                        event.eventTime - event.downTime < ViewConfiguration.getLongPressTimeout()) {
                        val number = hit(label, event.x, event.y)
                        if (number > 0) run.service?.seekParagraph(number)
                    }
                }
                else -> candidate = null
            }
            false
        }
    }

    private fun hit(label: TextView, x: Float, y: Float): Int {
        val layout = label.layout ?: return 0
        val text = label.text as? Spanned ?: return 0
        val localY = y.toInt() - label.totalPaddingTop + label.scrollY
        // Layout clamps the cell padding to the first or last line.
        val line = layout.getLineForVertical(localY)
        val start = layout.getLineStart(line)
        val end = layout.getLineVisibleEnd(line)
        if (end <= start) return 0
        val offset = label.getOffsetForPosition(x, y).coerceIn(start, end - 1)
        val marker = text.getSpans(offset, offset + 1, ReportParagraph::class.java).firstOrNull()
        return numbers[marker] ?: 0
    }
}
