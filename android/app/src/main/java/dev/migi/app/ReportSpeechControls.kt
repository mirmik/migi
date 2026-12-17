package dev.migi.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.Gravity
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.SeekBar
import com.google.android.material.button.MaterialButton

internal class ReportSpeechControls(context: Context, private val eventID: Long) : LinearLayout(context) {
    private var title = ""
    private var subscription: AutoCloseable? = null
    private val status = TextView(context).apply {
        textSize = 13f
        setTextColor(MigiPalette.muted)
    }
    private val times = TextView(context).apply {
        textSize = 13f
        setTextColor(MigiPalette.muted)
        gravity = Gravity.END
    }
    private var drag: SpeechTimeline? = null
    private val scrubber = SeekBar(context).apply {
        contentDescription = "Позиция чтения"
        progressTintList = ColorStateList.valueOf(MigiPalette.primary)
        thumbTintList = ColorStateList.valueOf(MigiPalette.primary)
        secondaryProgressTintList = ColorStateList.valueOf(MigiPalette.surfaceBright)
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onStartTrackingTouch(bar: SeekBar) {
                drag = currentClock()
            }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                val clock = drag ?: currentClock() ?: return
                showTime(value.toLong(), clock)
                if (drag == null) service()?.seek(clock.pointAt(value.toLong()))
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                val clock = drag ?: return
                drag = null
                service()?.seek(clock.pointAt(bar.progress.toLong()))
            }
        })
    }

    private fun currentClock(): SpeechTimeline? = ReportSpeech.current?.takeIf {
        it.eventID == eventID && it.service != null
    }?.track?.timeline

    private fun showTime(ms: Long, clock: SpeechTimeline) {
        fun stamp(value: Long) = "${value / 60000}:${(value / 1000 % 60).toString().padStart(2, '0')}"
        val prefix = if (clock.complete) "" else "≈"
        times.text = "${stamp(ms)} / $prefix${stamp(clock.duration)}"
    }

    private val progressTick = object : Runnable {
        override fun run() {
            val clock = currentClock() ?: return
            val run = ReportSpeech.current ?: return
            if (drag == null) {
                scrubber.max = clock.duration.toInt()
                scrubber.progress = run.positionMs.toInt()
                val gap = clock.sizes.indexOf(0)
                scrubber.secondaryProgress = if (gap < 0) scrubber.max else clock.marks[gap].toInt()
                showTime(run.positionMs, clock)
            }
            postDelayed(this, 250)
        }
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
        row.addView(times, LayoutParams(0, -2, 1f))
        addView(row)
        addView(scrubber, LayoutParams(-1, context.dp(40)))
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
        removeCallbacks(progressTick)
        drag = null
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
        val ready = run?.service != null
        scrubber.visibility = if (ready) VISIBLE else GONE
        times.visibility = scrubber.visibility
        removeCallbacks(progressTick)
        if (ready) post(progressTick) else drag = null
        if (run == null) return
        previous.isEnabled = ready && paragraphTarget(run.paragraphs, run.index, -1) != null
        next.isEnabled = ready && paragraphTarget(run.paragraphs, run.index, 1) != null
        toggle.isEnabled = ready && !run.finishing
        for (button in listOf(previous, next, toggle)) button.alpha = if (button.isEnabled) 1f else .35f
        toggle.setImageResource(if (run.playing) R.drawable.ic_pause else R.drawable.ic_play)
        toggle.contentDescription = if (run.playing) "Пауза" else "Продолжить"
        status.text = run.error ?: if (!ready) {
            if (run.radio) "Готовлю радиоверсию с помощью ИИ…" else "Подготовка чтения…"
        } else {
            val state = when {
                run.finishing -> "Достраиваю запись…"
                !run.playing -> "Пауза"
                run.buffering -> "Загрузка…"
                else -> if (run.radio) "Радиоверсия · ИИ" else "Чтение"
            }
            "$state · Абзац ${run.paragraphs[run.index]} из ${run.paragraphs.last()}"
        }
    }
}
