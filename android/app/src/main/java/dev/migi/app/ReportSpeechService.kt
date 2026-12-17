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

internal class SpeechRun(val eventID: Long, val title: String, val generation: Long) {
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

    fun position(context: Context, id: Long): Int {
        val saved = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
            .getString(BOOKMARK, null) ?: return 0
        return if (saved.startsWith("$id/")) saved.substringAfter('/').toIntOrNull() ?: 0 else 0
    }

    fun savePosition(context: Context, id: Long = 0, part: Int = 0) {
        val preferences = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
        preferences.edit().putString(BOOKMARK, if (part > 0) "$id/$part" else null).apply()
    }

    fun start(context: Context, id: Long, title: String, fromStart: Boolean = false) {
        val app = context.applicationContext
        val resume = if (fromStart) 0 else position(app, id)
        stop()
        val run = SpeechRun(id, title, ++generation)
        current = run
        changed()
        worker.execute {
            if (run.stale()) return@execute
            val result = runCatching {
                run.client = ReportClient(app)
                val raw = run.client.speech(id, -1, null)
                if (raw.startsWith("MIGI_ERROR:")) throw SpeechException(speechError(raw))
                val list = JSONObject(raw).getJSONArray("paragraphs")
                require(list.length() in 1..1024)
                run.paragraphs = List(list.length()) { list.getInt(it) }
                run.index = resume.coerceIn(run.paragraphs.indices)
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
                .setMediaMetadata(MediaMetadata.Builder().setTitle(run.title)
                    .setArtist("Абзац $paragraph из ${run.paragraphs.last()}").build())
                .build()
        }
        ReportSpeech.savePosition(this, run.eventID, run.index)
        player.setMediaItems(items, run.index, 0)
        player.prepare()
        player.play()
    }

    internal fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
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
            ReportSpeech.savePosition(this, run.eventID, index)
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
