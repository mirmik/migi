package dev.migi.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import org.json.JSONObject
import java.util.concurrent.Executors

internal class SpeechRun(val eventID: Long, val title: String, val generation: Long, val radio: Boolean) {
    var revision = ""
    val owner = ReportInbox.current
    lateinit var client: ReportClient
    lateinit var paragraphs: List<Int>
    @Volatile var index = 0
    @Volatile var playing = true
    var buffering = true
    var error: String? = null
    var service: ReportSpeechService? = null
    fun stale() = ReportSpeech.current !== this || owner !== ReportInbox.current
}

internal data class SpeechBookmark(val index: Int, val revision: String) {
    val radio get() = revision.isNotEmpty()

    fun resume(currentRevision: String, size: Int) =
        if (revision == currentRevision && index in 0 until size) index else 0

    companion object {
        // Version 0.19.0 stored only eventID/part for ordinary playback.
        fun parse(saved: String?, eventID: Long): SpeechBookmark? {
            val fields = saved?.split('/') ?: return null
            if (fields.size !in 2..3 || fields[0] != eventID.toString()) return null
            val index = fields[1].toIntOrNull()?.takeIf { it > 0 } ?: return null
            return SpeechBookmark(index, fields.getOrNull(2).orEmpty())
        }
    }
}

internal fun paragraphTarget(paragraphs: List<Int>, index: Int, delta: Int): Int? {
    val target = (paragraphs.getOrNull(index) ?: return null) + delta
    return paragraphs.indexOf(target).takeIf { it >= 0 }
}

// All player and view mutations are on the main looper. A run survives dismissal
// of the reader, while stale callbacks cannot restart an earlier selection.
internal object ReportSpeech {
    @Volatile var current: SpeechRun? = null
        private set
    private const val BOOKMARK = "report_speech_v1"
    private var generation = 0L
    private val worker = Executors.newSingleThreadExecutor()
    private val listeners = mutableSetOf<() -> Unit>()

    fun observe(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        listener()
        return AutoCloseable { listeners.remove(listener) }
    }

    fun changed() = listeners.toList().forEach { it() }

    fun pairingChanged(old: ReportInbox) {
        if (current?.owner === old) Handler(Looper.getMainLooper()).post {
            if (current?.owner === old) stop()
        }
    }

    fun stop() {
        val old = current ?: return
        current = null
        old.service?.clear()
        changed()
    }

    fun bookmark(context: Context, id: Long): SpeechBookmark? {
        val saved = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
            .getString(BOOKMARK, null)
        return SpeechBookmark.parse(saved, id)
    }

    fun savePosition(context: Context, run: SpeechRun? = null) {
        val saved = run?.takeIf { it.index > 0 }?.let { "${it.eventID}/${it.index}/${it.revision}" }
        context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
            .edit().putString(BOOKMARK, saved).apply()
    }

    fun start(context: Context, id: Long, title: String, radio: Boolean, fromStart: Boolean = false) {
        val app = context.applicationContext
        val saved = if (fromStart) null else bookmark(app, id)
        stop()
        val run = SpeechRun(id, title, ++generation, radio)
        current = run
        changed()
        worker.execute {
            if (run.stale()) return@execute
            val result = runCatching {
                run.client = ReportClient(app)
                val raw = run.client.speech(id, -1, if (radio) "prepare" else "", SpeechTransfer { run.stale() })
                if (raw.startsWith("MIGI_ERROR:")) {
                    val message = when {
                        !radio -> speechError(raw)
                        "HTTP 503" in raw -> "Модель занята. Попробуйте позже или нажмите «Слушать»."
                        "HTTP 413" in raw -> "Для радиоверсии текст слишком длинный. Доступно обычное чтение."
                        else -> "Не удалось подготовить радиоверсию. Можно послушать оригинал."
                    }
                    throw SpeechException(message)
                }
                val plan = JSONObject(raw)
                if (radio) {
                    run.revision = plan.getString("radio")
                    require(run.revision.matches(Regex("[a-f0-9]{32}")))
                }
                val list = plan.getJSONArray("paragraphs")
                require(list.length() in 1..1024)
                run.paragraphs = List(list.length()) { list.getInt(it) }
                run.index = saved?.resume(run.revision, run.paragraphs.size) ?: 0
            }
            app.mainExecutor.execute connect@{
                if (run.stale()) return@connect
                result.onFailure { fail(run, it) }.onSuccess {
                    val future = try {
                        val token = SessionToken(app, ComponentName(app, ReportSpeechService::class.java))
                        MediaController.Builder(app, token).buildAsync()
                    } catch (e: Exception) {
                        fail(run, e)
                        return@connect
                    }
                    future.addListener({
                        try {
                            if (!run.stale()) {
                                future.get()
                                val service = requireNotNull(ReportSpeechService.instance)
                                PlaybackService.pauseForSpeech(app)
                                service.begin(run)
                            }
                        } catch (e: Exception) {
                            fail(run, e)
                        } finally {
                            MediaController.releaseFuture(future)
                        }
                    }, app.mainExecutor)
                }
            }
        }
    }

    fun fail(run: SpeechRun, error: Throwable) {
        if (run.stale()) return
        run.error = generateSequence(error) { it.cause }.filterIsInstance<SpeechException>()
            .firstOrNull()?.message ?: speechError("")
        run.service?.clear()
        run.service = null
        changed()
    }
}

@UnstableApi
class ReportSpeechService : MediaSessionService(), Player.Listener {
    internal companion object {
        var instance: ReportSpeechService? = null
            private set
    }

    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private var active: SpeechRun? = null

    override fun onCreate() {
        super.onCreate()
        val sources = DefaultMediaSourceFactory(this)
            .setDataSourceFactory { SpeechDataSource() }
            .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy() {
                // A fresh synthesis is not a byte-range retry of a partial MP3.
                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo) = C.TIME_UNSET
            })
        player = ExoPlayer.Builder(this)
            .setMediaSourceFactory(sources)
            .setLoadControl(DefaultLoadControl.Builder()
                .setBufferDurationsMs(3000, 10000, 800, 1000).build())
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setHandleAudioBecomingNoisy(true)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
            .build()
        player.addListener(this)
        session = MediaSession.Builder(this, player).setId("report-speech").build()
        instance = this
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    internal fun begin(run: SpeechRun) {
        active = run
        run.service = this
        session.setSessionActivity(PendingIntent.getActivity(this, 42,
            Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_REPORT_ID, run.eventID),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        val items = run.paragraphs.mapIndexed { part, paragraph ->
            MediaItem.Builder()
                .setMediaId("${run.generation}/$part")
                .setUri("migi-speech://${run.generation}/$part")
                .setMimeType(MimeTypes.AUDIO_MPEG)
                .setMediaMetadata(MediaMetadata.Builder().setTitle(if (run.radio) "Радиоверсия · ${run.title}" else run.title)
                    .setArtist("Абзац $paragraph из ${run.paragraphs.last()}").build())
                .build()
        }
        ReportSpeech.savePosition(this, run)
        player.setMediaItems(items, run.index, 0)
        player.prepare()
        player.play()
    }

    internal fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
    }

    internal fun seekParagraph(number: Int) {
        val run = active ?: return
        if (run.radio || run.stale()) return
        val first = run.paragraphs.indexOf(number)
        if (first >= 0) player.seekToDefaultPosition(first)
    }

    internal fun jump(delta: Int) {
        val run = active ?: return
        val target = paragraphTarget(run.paragraphs, run.index, delta) ?: return
        player.seekToDefaultPosition(target)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        val run = active ?: return
        if (run.stale()) return
        if (player.playbackState == Player.STATE_ENDED) {
            ReportSpeech.savePosition(this)
            ReportSpeech.stop()
            return
        }
        val index = player.currentMediaItemIndex.coerceIn(run.paragraphs.indices)
        if (index != run.index) {
            run.index = index
            ReportSpeech.savePosition(this, run)
        }
        run.playing = player.playWhenReady
        run.buffering = player.playbackState == Player.STATE_BUFFERING
        ReportSpeech.changed()
    }

    override fun onPlayerError(error: PlaybackException) {
        active?.let { ReportSpeech.fail(it, error) }
    }

    internal fun clear() {
        active = null
        player.stop()
        player.clearMediaItems()
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        active?.let {
            it.service = null
            if (!it.stale()) ReportSpeech.stop()
        }
        session.release()
        player.release()
        super.onDestroy()
    }
}
