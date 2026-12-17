package dev.migi.app

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile

// FFmpeg emits headerless 48 kbit/s MPEG-2 Layer III at 24 kHz. Each 144-byte
// frame is exactly 24 ms. Concatenating complete responses preserves the clock.
internal const val MP3_BYTES_PER_MS = 6
private const val FRAME = 144
private const val PART_LIMIT = 370_000

internal data class SpeechPoint(val part: Int, val offsetMs: Long = 0)

/** Immutable snapshot. Estimates are only used by the scrubber, never by the decoder. */
internal class SpeechTimeline(val sizes: IntArray, val building: Int = -1, val received: Int = 0) {
    val completed = sizes.count { it > 0 }
    val complete = completed == sizes.size
    private val estimate = if (completed == 0) 6000L else (sizes.sumOf { it.toLong() } / completed / MP3_BYTES_PER_MS).coerceAtLeast(1000)
    val marks = LongArray(sizes.size + 1)
    init {
        sizes.forEachIndexed { i, size ->
            val duration = when {
                size > 0 -> size.toLong() / MP3_BYTES_PER_MS
                i == building -> maxOf(estimate, received.toLong() / MP3_BYTES_PER_MS + 500)
                else -> estimate
            }
            marks[i + 1] = marks[i] + duration
        }
    }

    val duration get() = marks.last()

    fun pointAt(ms: Long): SpeechPoint {
        val time = ms.coerceIn(0, duration - 1)
        val match = marks.binarySearch(time)
        val part = if (match >= 0) match else -match - 2
        val available = if (part == building) received else sizes[part]
        val offset = time - marks[part]
        return SpeechPoint(part, if (offset * MP3_BYTES_PER_MS < available) offset else 0)
    }

    // Only seek across known, contiguous audio. If there is a gap, open a new
    // window at the selected part. Earlier insertions cannot shift its clock.
    fun relative(origin: Int, target: SpeechPoint): Long? {
        if (target.part < origin || (origin until target.part).any { sizes[it] == 0 }) return null
        return marks[target.part] - marks[origin] + target.offsetMs
    }

    fun nextPart(playhead: Int): Int {
        // Keep playback supplied first, then close any gaps behind it.
        for (i in playhead..minOf(playhead + 2, sizes.lastIndex)) if (sizes[i] == 0) return i
        return sizes.indexOf(0)
    }
}

internal class SpeechTrack(private val directory: File, val count: Int) {
    private val audio = File(directory, "track.mp3")
    private val index = File(directory, "frames")
    private fun piece(part: Int) = File(directory, "$part.mp3")
    private val lock = Object()
    private val pending = ByteArray(PART_LIMIT)
    private val starts = LongArray(count)
    private var prefix = 0
    private var prefixBytes = 0L
    private var filling = -1
    private var used = 0
    private var streamed = false
    private var priority = -1
    private val lengths = IntArray(count)
    @Volatile var timeline: SpeechTimeline
        private set

    init {
        require(count in 1..1024)
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Speech cache unavailable")
        if (index.isFile && audio.isFile) {
            val entries = index.readLines()
            for (line in entries.take(count)) {
                val n = line.toIntOrNull() ?: break
                if (!validLength(n) || prefixBytes + n > audio.length()) break
                starts[prefix] = prefixBytes
                lengths[prefix++] = n
                prefixBytes += n
            }
        }
        // A crash between appending audio and committing its index must not
        // leave unindexed bytes in the next playback.
        if (audio.length() != prefixBytes) RandomAccessFile(audio, "rw").use { it.setLength(prefixBytes) }
        if (prefix == 0) index.delete()
        for (i in prefix until count) {
            val n = piece(i).length().toInt()
            if (validLength(n)) lengths[i] = n
        }
        appendReady()
        timeline = SpeechTimeline(lengths.copyOf())
        directory.setLastModified(System.currentTimeMillis())
    }

    private fun validLength(n: Int) = n in FRAME..PART_LIMIT && n % FRAME == 0

    // One writer. Completed out-of-order parts wait beside the growing MP3.
    // Replace the index last, so a failed write cannot mark partial audio ready.
    private fun appendReady() {
        while (prefix < count && lengths[prefix] > 0) {
            val part = prefix
            val file = piece(part)
            audio.outputStreamAppend(file)
            val tmp = File(directory, "frames.tmp")
            tmp.bufferedWriter().use { writer ->
                for (i in 0..part) writer.appendLine(lengths[i].toString())
            }
            if (!tmp.renameTo(index)) throw IOException("Cannot commit speech index")
            synchronized(lock) {
                starts[part] = prefixBytes
                prefixBytes += lengths[part]
                prefix++
                file.delete()
            }
        }
    }

    private fun File.outputStreamAppend(source: File) {
        java.io.FileOutputStream(this, true).use { output ->
            source.inputStream().use { it.copyTo(output) }
        }
    }

    fun prioritize(part: Int) = synchronized(lock) {
        priority = if (lengths[part] == 0) part else -1
    }

    fun superseded(part: Int) = synchronized(lock) { priority >= 0 && priority != part }

    fun begin(playhead: Int): Int = synchronized(lock) {
        filling = if (priority >= 0) priority else timeline.nextPart(playhead)
        used = 0
        streamed = false
        timeline = SpeechTimeline(lengths.copyOf(), filling)
        lock.notifyAll()
        filling
    }

    // A replacement synthesis may have a different duration. Only discard
    // pending bytes if the decoder has never seen them.
    fun retryUnplayed(): Boolean = synchronized(lock) {
        if (streamed) return false
        used = 0
        timeline = SpeechTimeline(lengths.copyOf(), filling)
        true
    }

    fun append(bytes: ByteArray): Boolean = synchronized(lock) {
        if (filling < 0 || bytes.size > PART_LIMIT - used) return true
        bytes.copyInto(pending, used)
        used += bytes.size
        if (used - timeline.received >= 1440) timeline = SpeechTimeline(lengths.copyOf(), filling, used)
        lock.notifyAll()
        false
    }

    fun commit() {
        val part = filling
        if (part < 0 || !validLength(used)) throw IOException("Incomplete MP3")
        // Validate every frame before publishing a seekable byte range.
        for (i in 0 until used step FRAME) {
            if (pending[i].toInt() != -1 || pending[i + 1].toInt() and 0xfe != 0xf2 ||
                pending[i + 2].toInt() and 0xfe != 0x64) throw IOException("Unexpected MP3 frame")
        }
        val tmp = File(directory, "part.tmp")
        tmp.outputStream().use { it.write(pending, 0, used) }
        if (!tmp.renameTo(piece(part))) throw IOException("Cannot save speech")
        synchronized(lock) {
            lengths[part] = used
            if (priority == part) priority = -1
            filling = -1
            used = 0
            lock.notifyAll()
        }
        appendReady()
        timeline = SpeechTimeline(lengths.copyOf())
    }

    /** Reads one logical MP3. Never expose a temporary EOF at the live edge. */
    fun read(origin: Int, position: Long, buffer: ByteArray, offset: Int, length: Int, cancelled: () -> Boolean): Int {
        synchronized(lock) {
            var part = origin
            var at = position
            while (!cancelled()) {
                if (part == count) return -1
                val size = lengths[part]
                if (size > 0) {
                    if (at >= size) {
                        at -= size
                        part++
                        continue
                    }
                    val n = minOf(length, size - at.toInt())
                    val joined = part < prefix
                    val base = if (joined) starts[part] else 0L
                    RandomAccessFile(if (joined) audio else piece(part), "r").use {
                        it.seek(base + at)
                        it.readFully(buffer, offset, n)
                    }
                    return n
                }
                if (part == filling && at < used) {
                    val n = minOf(length, used - at.toInt())
                    pending.copyInto(buffer, offset, at.toInt(), at.toInt() + n)
                    streamed = true
                    return n
                }
                try { lock.wait(100) } catch (_: InterruptedException) { throw InterruptedIOException() }
            }
        }
        throw InterruptedIOException()
    }
}
