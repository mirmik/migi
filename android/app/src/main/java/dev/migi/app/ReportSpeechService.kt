package dev.migi.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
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
import androidx.media3.extractor.DefaultExtractorsFactory
import java.io.File
import java.util.concurrent.Executors

internal class SpeechRun(val eventID: Long, val title: String, val generation: Long, val radio: Boolean) {
    var revision = ""
    val owner = ReportInbox.current
    lateinit var client: ReportClient
    lateinit var track: SpeechTrack
    var positionMs = 0L
    var finishing = false
    var hasPublished = false
    lateinit var paragraphs: List<Int>
    @Volatile var index = 0
    @Volatile var playing = true
    var buffering = true
    @Volatile var error: String? = null
    var service: ReportSpeechService? = null
    fun cancelled() = stale() || error != null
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

    fun forget(context: Context) {
        savePosition(context)
        val root = File(context.cacheDir, SpeechCache.DIRECTORY)
        worker.execute { root.deleteRecursively() }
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
                SpeechCache(app, run).prepare()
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
                                worker.execute {
                                    try {
                                        run.generate()
                                        if (!run.cancelled()) SpeechCache(app, run).prune()
                                    } catch (e: Exception) {
                                        app.mainExecutor.execute { if (!run.cancelled()) fail(run, e) }
                                    }
                                }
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
        run.error = if (run.finishing) {
            run.service?.let { savePosition(it) }
            "Не удалось достроить запись. Готовые абзацы сохранены."
        } else {
            generateSequence(error) { it.cause }.filterIsInstance<SpeechException>()
                .firstOrNull()?.message ?: speechError("")
        }
        run.service?.clear()
        run.service = null
        changed()
    }
}

@OptIn(UnstableApi::class)
class ReportSpeechService : MediaSessionService(), Player.Listener {
    internal companion object {
        var instance: ReportSpeechService? = null
            private set
    }

    private lateinit var player: ExoPlayer
    private lateinit var session: MediaSession
    private var active: SpeechRun? = null
    private var origin = 0
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            if (active == null) return
            refresh()
            if (active != null) handler.postDelayed(this, 200)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val sources = DefaultMediaSourceFactory(
            { SpeechDataSource() },
            DefaultExtractorsFactory().setConstantBitrateSeekingAlwaysEnabled(true),
        )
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
        run.track.prioritize(run.index)
        ReportSpeech.savePosition(this, run)
        val clock = run.track.timeline
        val point = SpeechPoint(run.index)
        openWindow(run, point, clock)
        player.play()
        handler.post(tick)
    }

    // One media item. During construction a jump across a hole rebases the
    // stream at the requested paragraph until the missing durations are known.
    private fun openWindow(run: SpeechRun, target: SpeechPoint, clock: SpeechTimeline) {
        origin = if (clock.relative(0, target) != null) 0 else target.part
        val item = MediaItem.Builder()
            .setMediaId(run.generation.toString())
            .setUri("migi-speech://${run.generation}/$origin")
            .setMimeType(MimeTypes.AUDIO_MPEG)
            .setMediaMetadata(MediaMetadata.Builder()
                .setTitle(if (run.radio) "Радиоверсия · ${run.title}" else run.title)
                .setArtist("Migi").build())
            .build()
        player.setMediaItem(item, requireNotNull(clock.relative(origin, target)))
        player.prepare()
    }

    internal fun toggle() {
        if (player.playWhenReady) player.pause() else player.play()
    }

    internal fun seekParagraph(number: Int) {
        val run = active ?: return
        if (run.radio || run.stale()) return
        val first = run.paragraphs.indexOf(number)
        if (first >= 0) seek(SpeechPoint(first))
    }

    internal fun jump(delta: Int) {
        val run = active ?: return
        val target = paragraphTarget(run.paragraphs, run.index, delta) ?: return
        seek(SpeechPoint(target))
    }

    internal fun seek(target: SpeechPoint) {
        val run = active ?: return
        if (run.stale() || target.part !in run.paragraphs.indices) return
        val clock = run.track.timeline
        run.track.prioritize(target.part)
        val relative = clock.relative(origin, target)
        val ended = run.finishing
        run.finishing = false
        if (relative != null && player.isCurrentMediaItemSeekable) {
            player.seekTo(relative)
        } else {
            openWindow(run, target, clock)
        }
        if (ended) player.play()
        refresh()
    }

    override fun onEvents(player: Player, events: Player.Events) = refresh()

    private fun refresh() {
        val run = active ?: return
        if (run.stale()) return
        val clock = run.track.timeline
        if (player.playbackState == Player.STATE_ENDED) {
            if (clock.complete) {
                ReportSpeech.savePosition(this)
                ReportSpeech.stop()
                return
            }
            run.finishing = true
        }
        run.positionMs = (clock.marks[origin] + player.currentPosition.coerceAtLeast(0))
            .coerceAtMost(clock.duration)
        val index = clock.pointAt(run.positionMs).part
        val playing = player.playWhenReady && !run.finishing
        val buffering = player.playbackState == Player.STATE_BUFFERING
        val changed = index != run.index || playing != run.playing || buffering != run.buffering ||
            run.service != null && !run.hasPublished
        if (index != run.index) {
            run.index = index
            ReportSpeech.savePosition(this, run)
        }
        run.playing = playing
        run.buffering = buffering
        if (changed) {
            run.hasPublished = true
            ReportSpeech.changed()
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        active?.let { ReportSpeech.fail(it, error) }
    }

    internal fun clear() {
        active = null
        handler.removeCallbacks(tick)
        player.stop()
        player.clearMediaItems()
        stopSelf()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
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
