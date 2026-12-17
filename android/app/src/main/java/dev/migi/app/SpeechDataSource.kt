package dev.migi.app

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Native callbacks run on a producer thread. Media3 may interrupt its loader at any time.
internal class SpeechTransfer(private val stale: () -> Boolean) {
    private val chunks = ArrayBlockingQueue<ByteArray>(32)
    @Volatile private var closed = false
    @Volatile private var failure: IOException? = null

    fun isCancelled() = closed || stale()

    // Returning true tells the QUIC loop to close its connection.
    fun receive(bytes: ByteArray): Boolean {
        try {
            while (!isCancelled()) {
                if (chunks.offer(bytes, 100, TimeUnit.MILLISECONDS)) return false
            }
        } catch (_: InterruptedException) {
            closed = true
        }
        return true
    }

    fun finish(error: IOException?) {
        failure = error
        receive(ByteArray(0))
    }

    fun take(): ByteArray {
        try {
            while (!isCancelled()) {
                val data = chunks.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (data.isEmpty()) failure?.let { throw it }
                return data
            }
        } catch (_: InterruptedException) {
            // Media3 cancels a load by interrupting read().
        }
        close()
        throw InterruptedIOException()
    }

    fun close() { closed = true }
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

@UnstableApi
internal class SpeechDataSource : BaseDataSource(true) {
    private var uri: Uri? = null
    private var transfer: SpeechTransfer? = null
    private var pending = ByteArray(0)
    private var offset = 0
    private var eof = false

    override fun getUri() = uri

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val address = dataSpec.uri
        val run = ReportSpeech.current ?: throw InterruptedIOException()
        val part = address.lastPathSegment?.toIntOrNull() ?: throw IOException("Missing speech part")
        if (address.scheme != "migi-speech" || address.authority != run.generation.toString() ||
            part !in run.paragraphs.indices || dataSpec.position != 0L) throw IOException("Invalid speech source")
        uri = address
        eof = false
        pending = ByteArray(0)
        offset = 0
        val pipe = SpeechTransfer { run.stale() }
        transfer = pipe
        thread(name = "report-speech", isDaemon = true) {
            try {
                // Keep at most one future part in flight. Pausing stops further synthesis.
                while (!pipe.isCancelled() && (part > run.index + 1 || (!run.playing && part > run.index))) {
                    Thread.sleep(80)
                }
                for (attempt in 0..2) {
                    if (pipe.isCancelled()) return@thread
                    val result = run.client.speech(run.eventID, part, run.revision, pipe)
                    if (result.startsWith("MIGI_ERROR:request returned HTTP 503") && attempt < 2) {
                        Thread.sleep(750)
                        continue
                    }
                    if (result.startsWith("MIGI_ERROR:")) throw SpeechException(speechError(result))
                    pipe.finish(null)
                    return@thread
                }
            } catch (e: Exception) {
                pipe.finish(e as? IOException ?: IOException(e))
            }
        }
        transferStarted(dataSpec)
        return C.LENGTH_UNSET.toLong()
    }

    override fun read(buffer: ByteArray, position: Int, length: Int): Int {
        if (length == 0) return 0
        if (eof) return C.RESULT_END_OF_INPUT
        if (offset == pending.size) {
            pending = transfer?.take() ?: throw InterruptedIOException()
            offset = 0
            if (pending.isEmpty()) {
                eof = true
                return C.RESULT_END_OF_INPUT
            }
        }
        val count = minOf(length, pending.size - offset)
        pending.copyInto(buffer, position, offset, offset + count)
        offset += count
        bytesTransferred(count)
        return count
    }

    override fun close() {
        transfer?.close()
        transfer = null
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }
}
