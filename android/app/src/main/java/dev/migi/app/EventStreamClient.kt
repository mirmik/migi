package dev.migi.app

import android.content.Context
import android.net.Uri
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.function.IntConsumer
import java.time.Instant
import kotlin.math.min
import kotlin.random.Random
import org.json.JSONObject

data class AgentEvent(
    val id: Long,
    val kind: String,
    val agent: String,
    val title: String,
    val body: String,
    val createdAt: Instant,
    val artifact: ArtifactReference? = null,
    val replay: Boolean = false,
) {
    internal inline fun deliver(accept: (AgentEvent) -> Boolean, notify: (AgentEvent) -> Unit) {
        // Replayed events still update local state before the client acknowledges them.
        if (accept(this) && !replay) notify(this)
    }
}

internal object NativeQuicClient {
    external fun reportSpeech(endpoint: String, certificatePin: String, credential: String, eventID: Long, part: Int, radio: String, callback: SpeechTransfer): String
    external fun reportRequest(endpoint: String, certificatePin: String, credential: String, before: Long, eventID: Long): String
    external fun chatRequest(endpoint: String, certificatePin: String, credential: String, body: String, limit: Int): String
    external fun uploadVoiceFile(endpoint: String, certificatePin: String, credential: String,
        name: String, mime: String, fileDescriptor: Int, size: Long): String
    external fun voiceRequest(endpoint: String, certificatePin: String, credential: String,
        voiceId: String, decision: String): String

    init {
        System.loadLibrary("migi_quiche")
    }

    external fun run(
        endpoint: String,
        deviceID: String,
        certificatePin: String,
        credential: String,
        appVersion: String,
        callback: NativeCallbacks,
    ): String?

    external fun pair(
        endpoint: String,
        certificatePin: String,
        secret: String,
        deviceID: String,
        deviceName: String,
    ): String

    external fun releaseMetadata(
        endpoint: String,
        certificatePin: String,
        credential: String,
        artifactID: String,
        transfer: NativeReleaseDownload,
    ): String

    external fun downloadRelease(
        endpoint: String,
        certificatePin: String,
        credential: String,
        artifactID: String,
        fileDescriptor: Int,
        maxBytes: Long,
        transfer: NativeReleaseDownload,
    ): String

    external fun listSharedFiles(
        endpoint: String,
        certificatePin: String,
        credential: String,
    ): String

    external fun listSavedPlaylists(
        endpoint: String,
        certificatePin: String,
        credential: String,
    ): String

    external fun startSavedPlaylist(
        endpoint: String,
        certificatePin: String,
        credential: String,
        playlistID: String,
    ): String

    external fun getSavedPlaylist(
        endpoint: String,
        certificatePin: String,
        credential: String,
        playlistID: String,
    ): String

    external fun uploadSharedFile(
        endpoint: String,
        certificatePin: String,
        credential: String,
        name: String,
        mime: String,
        fileDescriptor: Int,
        size: Long,
        progress: IntConsumer?,
    ): String

    external fun downloadSharedFile(
        endpoint: String,
        certificatePin: String,
        credential: String,
        fileID: String,
        fileDescriptor: Int,
        maxBytes: Long,
        thumbnail: Boolean = false,
        progress: IntConsumer? = null,
    ): String

    external fun downloadMediaChunk(endpoint: String, certificatePin: String, credential: String,
        mediaID: String, sha256: String, offset: Long, size: Long, fileDescriptor: Int): String

    external fun downloadMedia(
		endpoint: String,
		certificatePin: String,
		credential: String,
		mediaID: String,
		fileDescriptor: Int,
		maxBytes: Long,
	): String
}

internal class NativeCallbacks(
    private val generation: Int,
    private val isCurrent: (Int) -> Boolean,
    private val stateConsumer: (String) -> Unit,
    private val lineConsumer: (String) -> Long,
) {
    @Volatile
    private var stopped = false

    fun stop() {
        stopped = true
    }

    fun isClosed(): Boolean = stopped || !isCurrent(generation)

    fun onState(state: String) {
        if (!isClosed()) stateConsumer(state)
    }

    fun onLine(line: String): Long = if (isClosed()) 0 else lineConsumer(line)
}

class EventStreamClient(
    private val context: Context,
    private val endpoint: String,
    private val certificatePin: String,
    private val credential: String,
    private val onState: (String) -> Unit,
    private val onEvent: (AgentEvent) -> Unit,
) : AutoCloseable {
    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val releases = ReleaseRepository(context)
    private val reports = ReportInbox.current
    private val deviceID = DeviceIdentity.get(context)
    private val appVersion = "${BuildConfig.APPLICATION_ID};${BuildConfig.VERSION_CODE};${Uri.encode(BuildConfig.VERSION_NAME)}"

    @Volatile
    private var closed = false
    @Volatile
    private var generation = 0
    @Volatile
    private var callbacks: NativeCallbacks? = null
    private var attempt = 0

    fun start() {
        executor.execute(::connect)
    }

    fun reconnectNow(reason: String) {
        if (closed) return
        generation++
        callbacks?.stop()
        callbacks = null
        attempt = 0
        onState(reason)
        executor.execute(::connect)
    }

    private fun connect() {
        if (closed) return
        val runGeneration = ++generation
        val runCallbacks = NativeCallbacks(
            generation = runGeneration,
            isCurrent = { !closed && generation == it },
            stateConsumer = { state ->
                if (state.startsWith("Connected with h3")) attempt = 0
                onState(state)
            },
            lineConsumer = ::consumeLine,
        )
        callbacks = runCallbacks
        val error = runCatching {
            NativeQuicClient.run(endpoint, deviceID, certificatePin, credential, appVersion, runCallbacks)
        }.getOrElse {
            Log.e(TAG, "Native QUIC client failed", it)
            it.message ?: it.javaClass.simpleName
        }
        if (closed || generation != runGeneration) return
        callbacks = null
        if (error?.contains("HTTP 401") == true) {
            CredentialStore(context).clear()
            onState("Device credential rejected; scan a new pairing QR")
            close()
            return
        }
        scheduleReconnect(error ?: "Connection stopped")
    }

    private fun consumeLine(line: String): Long {
        val event = runCatching {
            val json = JSONObject(line)
            if (json.optString("type") == "heartbeat") return 0
            AgentEvent(
                id = json.getLong("id"),
                kind = json.getString("kind"),
                agent = json.optString("agent"),
                title = json.getString("title"),
                body = json.optString("body"),
                createdAt = Instant.parse(json.getString("created_at")),
                replay = json.optBoolean("replay", false),
                artifact = json.optJSONObject("artifact")?.let {
                    ArtifactReference(
                        id = it.getString("id"),
                        packageName = it.getString("package_name"),
                        versionCode = it.getLong("version_code"),
                        versionName = it.getString("version_name"),
                    )
                },
            ).also {
                require(it.id > 0) { "Invalid event ID" }
                require(it.kind != RELEASE_EVENT_KIND || it.artifact != null) {
                    "Release event has no artifact reference"
                }
            }
        }.getOrElse {
            onState("Ignored malformed event: ${it.message}")
            return 0
        }
        return runCatching {
            val lastID = releases.lastEventID()
            if (event.id <= lastID) return event.id
            if (event.kind == FILTERED_EVENT_KIND) {
                if (releases.advanceEventCursor(event.id)) event.id else 0
            } else if (event.kind == RELEASE_EVENT_KIND) {
                releases.recordReleaseAndAdvance(event)
                runCatching { onEvent(event) }
                    .onFailure { Log.e(TAG, "Failed to notify for durable release event ${event.id}", it) }
                event.id
            } else {
                if (event.kind == AgentReport.EVENT_KIND) reports.receive(event)
                if (event.kind == FILE_EVENT_KIND) {
                    context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
                        .edit()
                        .putLong(MainActivity.KEY_FILES_GENERATION, event.id)
                        .apply()
                }
                if (event.kind != FILE_EVENT_KIND || event.agent != "device:$deviceID") {
                    onEvent(event)
                }
                if (releases.advanceEventCursor(event.id)) event.id else 0
            }
        }.getOrElse {
            // Stop the stream before a later ACK can cover this failed event.
            Log.e(TAG, "Failed to process event ${event.id}", it)
            -1L
        }
    }

    private fun scheduleReconnect(reason: String) {
        if (closed) return
        val base = min(1L shl min(attempt, 6), 60L)
        attempt++
        val delay = base * 1000 + Random.nextLong(0, 500)
        onState("$reason; retrying in ${delay / 1000}s")
        executor.schedule(::connect, delay, TimeUnit.MILLISECONDS)
    }

    override fun close() {
        if (closed) return
        closed = true
        generation++
        callbacks?.stop()
        callbacks = null
        executor.shutdownNow()
        releases.close()
    }

    companion object {
        private const val RELEASE_EVENT_KIND = "app.update_available"
        private const val FILTERED_EVENT_KIND = "internal.filtered"
        private const val FILE_EVENT_KIND = "file.available"
        private const val TAG = "MigiEventStream"
    }
}
