package dev.migi.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException

// JNI invokes these on the single synthesis worker, independent of player seeks.
internal class SpeechTransfer(
    private val sink: (ByteArray) -> Boolean = { false },
    private val stale: () -> Boolean,
) {
    // A rapid jump away and back cannot revive a transfer already aborted by JNI.
    private var stopped = false
    fun isCancelled(): Boolean {
        if (!stopped) stopped = stale()
        return stopped
    }
    fun receive(bytes: ByteArray) = isCancelled() || sink(bytes)
}

internal fun speechError(raw: String): String = when {
    "HTTP 409" in raw -> "Радиоверсия устарела. Запустите её ещё раз."
    "HTTP 503" in raw -> "Синтезатор занят. Попробуйте чуть позже."
    "HTTP 501" in raw || "HTTP 404" in raw -> "Чтение недоступно на сервере."
    "HTTP 422" in raw -> "В отчёте нет текста для чтения."
    "HTTP 413" in raw -> "Отчёт слишком длинный для чтения."
    else -> "Чтение прервано. Проверьте соединение и повторите."
}

internal class SpeechException(message: String) : IOException(message)

internal fun SpeechRun.generate() {
    while (!cancelled() && !track.timeline.complete) {
        val part = track.begin(index)
        if (part < 0) return
        val transfer = SpeechTransfer(track::append) { cancelled() || track.superseded(part) }
        for (attempt in 0..4) {
            if (transfer.isCancelled()) break
            val result = client.speech(eventID, part, revision, transfer)
            if (result.startsWith("MIGI_ERROR:")) {
                if (transfer.isCancelled()) break
                val busy = result.startsWith("MIGI_ERROR:request returned HTTP 503")
                val transient = "HTTP 502" in result || "request returned HTTP" !in result
                if ((busy && attempt < 4 || transient && attempt == 0) && track.retryUnplayed()) {
                    Thread.sleep(250L * (attempt + 1))
                    continue
                }
                throw SpeechException(speechError(result))
            }
            track.commit()
            break
        }
    }
}

@UnstableApi
internal class SpeechDataSource : BaseDataSource(false) {
    private var uri: Uri? = null
    private var source: SpeechRun? = null
    private var origin = 0
    private var position = 0L

    override fun getUri() = uri

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val address = dataSpec.uri
        val run = ReportSpeech.current ?: throw InterruptedIOException()
        origin = address.lastPathSegment?.toIntOrNull() ?: throw IOException("Missing speech origin")
        if (address.scheme != "migi-speech" || address.authority != run.generation.toString() ||
            origin !in run.paragraphs.indices) throw IOException("Invalid speech source")
        position = dataSpec.position
        uri = address
        source = run
        transferStarted(dataSpec)
        val clock = run.track.timeline
        return if (clock.complete) {
            ((clock.duration - clock.marks[origin]) * MP3_BYTES_PER_MS - position).coerceAtLeast(0)
        } else C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val run = source ?: throw InterruptedIOException()
        val count = run.track.read(origin, position, buffer, offset, length, run::cancelled)
        if (count < 0) return C.RESULT_END_OF_INPUT
        position += count
        bytesTransferred(count)
        return count
    }

    override fun close() {
        source = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }
}
