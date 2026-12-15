package dev.migi.app

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.SpannableString
import android.text.TextUtils
import android.text.style.ClickableSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.widget.NestedScrollView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import io.noties.markwon.Markwon
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

/** The archive and the live stream meet here. Only open() requests a full report. */
internal class ReportFeed(private val activity: Activity, header: View) {
    private val worker = Executors.newFixedThreadPool(2)
    private var inbox = ReportInbox.current
    private var subscription: AutoCloseable? = null
    private var timeline = ReportTimeline()
    private var loading = false
    private var started = false
    private var reader: BottomSheetDialog? = null
    private val opened = android.util.LruCache<Long, AgentReport>(3)
    private val markdown by lazy { Markwon.create(activity) }
    private val date = DateTimeFormatter.ofPattern("d MMM · HH:mm").withZone(ZoneId.systemDefault())
    private val footer = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, activity.dp(8), 0, activity.dp(28))
    }
    private val notice = label(14f, MigiPalette.muted).apply {
        gravity = Gravity.CENTER
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        setPadding(0, activity.dp(12), 0, activity.dp(12))
    }
    private val earlier = MaterialButton(activity).apply {
        isAllCaps = false
        setOnClickListener { loadPage() }
    }
    private val cards = object : BaseAdapter() {
        override fun getCount() = timeline.rows.size
        override fun getItem(position: Int) = timeline.rows[position]
        override fun getItemId(position: Int) = getItem(position).eventID
        override fun hasStableIds() = true
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View =
            (convertView as? Card ?: Card()).apply { bind(getItem(position)) }
    }

    val view = ListView(activity).apply {
        divider = null
        isVerticalScrollBarEnabled = false
        setSelector(android.R.color.transparent)
        setPadding(activity.dp(20), 0, activity.dp(20), 0)
        addHeaderView(header, null, false)
        footer.addView(notice)
        footer.addView(earlier)
        addFooterView(footer, null, false)
        adapter = cards
        setOnItemClickListener { _, _, _, id -> if (id > 0) open(id) }
    }

    fun start() {
        if (subscription != null) return
        if (inbox !== ReportInbox.current) reset()
        subscription = inbox.subscribe { activity.runOnUiThread {
            if (subscription == null) return@runOnUiThread
            if (inbox !== ReportInbox.current) {
                stop()
                start()
            } else {
                receive()
            }
        } }
        receive()
        if (!started && timeline.rows.isEmpty()) loadPage()
    }

    fun stop() {
        subscription?.close()
        subscription = null
    }

    fun destroy() {
        stop()
        reader?.dismiss()
        worker.shutdownNow()
    }

    private fun reset() {
        reader?.dismiss()
        inbox = ReportInbox.current
        opened.evictAll()
        loading = false
        started = false
        timeline = ReportTimeline()
        cards.notifyDataSetChanged()
    }

    private fun receive() {
        val live = inbox.snapshot()
        if (live.isEmpty()) return
        val first = view.firstVisiblePosition
        val anchor = timeline.rows.getOrNull(first - view.headerViewsCount)?.eventID
        val offset = view.getChildAt(0)?.top ?: 0
        timeline.mergeLive(live)
        cards.notifyDataSetChanged()
        if (anchor != null) {
            val index = timeline.rows.indexOfFirst { it.eventID == anchor }
            if (index >= 0) view.setSelectionFromTop(index + view.headerViewsCount, offset)
        }
        updateFooter()
    }

    private fun loadPage() {
        if (loading || !timeline.more || worker.isShutdown) return
        started = true
        loading = true
        updateFooter()
        val before = timeline.before
        val owner = inbox
        worker.execute {
            val result = runCatching { ReportClient(activity.applicationContext).list(before) }
            activity.runOnUiThread {
                if (worker.isShutdown || owner !== ReportInbox.current || owner !== inbox) return@runOnUiThread
                loading = false
                result.onSuccess { page ->
                    if (before == 0L || before == timeline.before) timeline.addPage(page)
                    cards.notifyDataSetChanged()
                }
                updateFooter(result.exceptionOrNull())
            }
        }
    }

    private fun updateFooter(error: Throwable? = null) {
        notice.text = when {
            loading -> "Загружаю отчёты…"
            error is ReportClient.Unpaired -> "Для доступа к отчётам подключите телефон к серверу Migi."
            error is ReportClient.NotFound -> "На этом сервере архив отчётов пока недоступен."
            error != null -> "Не удалось загрузить отчёты."
            timeline.rows.isEmpty() -> "Здесь появятся финальные ответы агентов."
            else -> ""
        }
        notice.visibility = if (notice.text.isEmpty()) View.GONE else View.VISIBLE
        earlier.visibility = if (!loading && timeline.more && error !is ReportClient.Unpaired) View.VISIBLE else View.GONE
        earlier.text = if (error == null) "Более ранние отчёты" else "Повторить"
    }

    private fun label(size: Float, color: Int = MigiPalette.text, weight: Int = Typeface.NORMAL) =
        TextView(activity).apply { applyMigiText(size, color, weight) }

    private inner class Card : LinearLayout(activity) {
        private val project = label(16f, MigiPalette.primary, Typeface.BOLD).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val time = label(12f, MigiPalette.muted)
        private val preview = label(15f).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.18f)
        }
        private val agent = label(12f, MigiPalette.muted)
        init {
            orientation = VERTICAL
            val pad = activity.dp(16)
            setPadding(0, 0, 0, activity.dp(10))
            addView(LinearLayout(activity).apply {
                orientation = VERTICAL
                background = rippleDrawable(activity, MigiPalette.surface, 20)
                setPadding(pad, pad, pad, pad)
                addView(LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    addView(project, LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) })
                    addView(time)
                })
                addView(preview, LayoutParams(-1, -2).apply { topMargin = activity.dp(9) })
                addView(agent, LayoutParams(-1, -2).apply { topMargin = activity.dp(10) })
            }, LayoutParams(-1, -2))
        }

        fun bind(report: AgentReport) {
            project.text = report.project
            time.text = date.format(report.createdAt)
            val text = formatted(report.body).toString().trim()
            val lead = text.substringBefore("\n\n")
            preview.text = (if (lead.length >= 70) lead else text).replace(whitespace, " ")
            agent.text = report.agent
        }
    }

    // Keep source text accessible, including local paths hidden by Markdown links.
    // Very large reports stay plain to bound the number of spans on the UI thread.
    private fun formatted(source: String): CharSequence {
        if (source.length > 64 * 1024) return source
        return runCatching {
            SpannableString(markdown.toMarkdown(source)).apply {
                getSpans(0, length, ClickableSpan::class.java).forEach { removeSpan(it) }
            }.takeIf { it.isNotBlank() } ?: source
        }.getOrDefault(source)
    }

    fun open(eventID: Long) {
        if (inbox !== ReportInbox.current) reset()
        reader?.dismiss()
        val sheet = BottomSheetDialog(activity)
        reader = sheet
        sheet.setOnDismissListener { if (reader === sheet) reader = null }
        val pad = activity.dp(20)
        val heading = label(19f, weight = Typeface.BOLD).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val byline = label(13f, MigiPalette.muted)
        val source = label(13f, MigiPalette.primary, Typeface.BOLD).apply {
            setText(R.string.report_source)
            gravity = Gravity.CENTER
            setPadding(activity.dp(12), 0, activity.dp(12), 0)
            background = rippleDrawable(activity, MigiPalette.surfaceBright, 18)
            visibility = View.GONE
        }
        val body = label(16f).apply {
            setTextIsSelectable(true)
            setLineSpacing(0f, 1.25f)
            setPadding(0, pad, 0, pad)
        }
        val close = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_close)
            contentDescription = "Закрыть отчёт"
            imageTintList = ColorStateList.valueOf(MigiPalette.text)
            background = rippleDrawable(activity, Color.TRANSPARENT, 24)
            setOnClickListener { sheet.dismiss() }
        }
        val retry = MaterialButton(activity).apply {
            text = "Повторить"
            isAllCaps = false
            visibility = View.GONE
            setOnClickListener { open(eventID) }
        }
        sheet.setContentView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
                addView(source, LinearLayout.LayoutParams(-2, activity.dp(40)))
                addView(close, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
            })
            addView(byline)
            addView(NestedScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(-1, -2, 1f).apply {
                topMargin = activity.dp(10)
            })
            addView(retry)
        })
        fun display(report: AgentReport) {
            heading.text = report.project
            byline.text = activity.getString(R.string.report_byline, report.agent, date.format(report.createdAt))
            val rendered = formatted(report.body)
            body.text = rendered
            if (rendered.toString() != report.body) {
                source.visibility = View.VISIBLE
                var showSource = false
                source.setOnClickListener {
                    showSource = !showSource
                    body.text = if (showSource) report.body else rendered
                    source.setText(if (showSource) R.string.report_read else R.string.report_source)
                }
            }
        }
        val cached = timeline.complete(eventID) ?: opened.get(eventID)
            ?: inbox.snapshot().find { it.eventID == eventID && !it.truncated }
        if (cached != null) {
            display(cached)
        } else {
            heading.text = "Отчёт"
            body.text = "Загружаю полный текст…"
            val owner = inbox
            worker.execute {
                val result = runCatching { ReportClient(activity.applicationContext).full(eventID) }
                activity.runOnUiThread {
                    if (worker.isShutdown || owner !== ReportInbox.current || reader !== sheet) return@runOnUiThread
                    result.onSuccess {
                        opened.put(eventID, it)
                        display(it)
                    }.onFailure {
                        body.text = if (it is ReportClient.NotFound) "Полный отчёт недоступен на сервере."
                            else "Не удалось загрузить полный отчёт."
                        retry.visibility = View.VISIBLE
                    }
                }
            }
        }
        sheet.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        sheet.show()
    }

    private companion object {
        val whitespace = Regex("\\s+")
    }
}
