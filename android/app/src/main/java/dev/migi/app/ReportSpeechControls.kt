package dev.migi.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton

internal class ReportSpeechControls(context: Context, private val eventID: Long) : LinearLayout(context) {
    private var title = ""
    private var subscription: AutoCloseable? = null
    private val status = TextView(context).apply {
        textSize = 13f
        setTextColor(MigiPalette.muted)
    }
    private val start = MaterialButton(context).apply {
        isAllCaps = false
        setIconResource(R.drawable.ic_play)
        setOnClickListener { ReportSpeech.start(context, eventID, title, radio = false) }
    }
    private val radio = MaterialButton(context).apply {
        isAllCaps = false
        text = "Радиоверсия"
        backgroundTintList = ColorStateList.valueOf(MigiPalette.surfaceBright)
        setTextColor(MigiPalette.primary)
        setOnClickListener { ReportSpeech.start(context, eventID, title, radio = true) }
    }
    private val restart = MaterialButton(context).apply {
        text = "С начала"
        isAllCaps = false
        setOnClickListener {
            val saved = ReportSpeech.bookmark(context, eventID) ?: return@setOnClickListener
            ReportSpeech.start(context, eventID, title, radio = saved.radio, fromStart = true)
        }
    }
    private val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    private fun control(icon: Int, description: String, action: () -> Unit) =
        ImageButton(context).apply {
            setImageResource(icon)
            contentDescription = description
            background = rippleDrawable(context, Color.TRANSPARENT, 24)
            imageTintList = ColorStateList.valueOf(MigiPalette.primary)
            setOnClickListener { action() }
            row.addView(this, LayoutParams(context.dp(48), context.dp(48)))
        }

    private val previous = control(R.drawable.ic_previous, "Предыдущий абзац") { service()?.jump(-1) }
    private val toggle = control(R.drawable.ic_pause, "Пауза") { service()?.toggle() }
    private val next = control(R.drawable.ic_next, "Следующий абзац") { service()?.jump(1) }

    init {
        visibility = GONE
        orientation = VERTICAL
        addView(LinearLayout(context).apply {
            addView(start, LayoutParams(0, -2, 1f))
            addView(radio, LayoutParams(0, -2, 1f).apply { marginStart = context.dp(8) })
        })
        addView(restart)
        control(R.drawable.ic_stop, "Остановить чтение") { ReportSpeech.stop() }
        addView(row)
        addView(status)
    }

    fun bind(project: String) {
        title = project
        visibility = VISIBLE
        if (isAttachedToWindow) observe()
    }

    private fun service() = ReportSpeech.current?.takeIf { it.eventID == eventID }?.service

    private fun observe() {
        subscription?.close()
        subscription = ReportSpeech.observe(::render)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (visibility == VISIBLE) observe()
    }

    override fun onDetachedFromWindow() {
        subscription?.close()
        subscription = null
        super.onDetachedFromWindow()
    }

    private fun render() {
        val run = ReportSpeech.current?.takeIf { it.eventID == eventID }
        val active = run != null && run.error == null
        val saved = if (active) null else ReportSpeech.bookmark(context, eventID)
        restart.visibility = if (saved != null) VISIBLE else GONE
        restart.text = if (saved?.radio == true) "Радиоверсия с начала" else "Оригинал с начала"
        start.text = if (saved?.radio == false) "Продолжить" else "Слушать"
        radio.text = if (saved?.radio == true) "Продолжить радио" else "Радиоверсия"
        start.visibility = if (active) GONE else VISIBLE
        radio.visibility = start.visibility
        row.visibility = if (active) VISIBLE else GONE
        status.visibility = if (run == null) GONE else VISIBLE
        if (run == null) return
        val ready = run.service != null
        previous.isEnabled = ready && paragraphTarget(run.paragraphs, run.index, -1) != null
        next.isEnabled = ready && paragraphTarget(run.paragraphs, run.index, 1) != null
        toggle.isEnabled = ready
        for (button in listOf(previous, next, toggle)) button.alpha = if (button.isEnabled) 1f else .35f
        toggle.setImageResource(if (run.playing) R.drawable.ic_pause else R.drawable.ic_play)
        toggle.contentDescription = if (run.playing) "Пауза" else "Продолжить"
        status.text = run.error ?: if (!ready) {
            if (run.radio) "Готовлю радиоверсию с помощью ИИ…" else "Подготовка чтения…"
        } else {
            val state = when {
                !run.playing -> "Пауза"
                run.buffering -> "Загрузка…"
                else -> if (run.radio) "Радиоверсия · ИИ" else "Чтение"
            }
            "$state · Абзац ${run.paragraphs[run.index]} из ${run.paragraphs.last()}"
        }
    }
}
