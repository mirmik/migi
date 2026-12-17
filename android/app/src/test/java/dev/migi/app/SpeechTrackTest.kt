package dev.migi.app

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechTrackTest {
    @get:Rule val folder = TemporaryFolder()

    private fun frames(n: Int, id: Int) = ByteArray(144 * n) {
        when (it % 144) {
            0 -> 0xff.toByte()
            1 -> 0xf3.toByte()
            2 -> 0x64
            else -> id.toByte()
        }
    }

    private fun SpeechTrack.finish(bytes: ByteArray) {
        assertFalse(append(bytes))
        commit()
    }

    @Test fun exactClockAndSeekBoundaries() {
        val clock = SpeechTimeline(intArrayOf(1440, 2880, 4320))
        assertTrue(clock.complete)
        assertArrayEquals(longArrayOf(0, 240, 720, 1440), clock.marks)
        assertEquals(SpeechPoint(0, 239), clock.pointAt(239))
        assertEquals(SpeechPoint(1), clock.pointAt(240))
        assertEquals(SpeechPoint(2, 719), clock.pointAt(1440))
        assertEquals(500L, clock.relative(1, SpeechPoint(2, 20)))
        assertNull(clock.relative(2, SpeechPoint(0)))
        assertEquals(-1, clock.nextPart(1))
    }

    @Test fun estimatesCannotSeekIntoUnwrittenAudioOrShiftThePlaybackWindow() {
        val clock = SpeechTimeline(intArrayOf(0, 2880, 0), 2, 1440)
        assertNull(clock.relative(0, SpeechPoint(1)))
        assertEquals(480L, clock.relative(1, SpeechPoint(2)))
        assertEquals(SpeechPoint(0), clock.pointAt(500))
        assertEquals(SpeechPoint(2, 200), clock.pointAt(clock.marks[2] + 200))
        assertEquals(SpeechPoint(2), clock.pointAt(clock.marks[2] + 250))
        val filled = SpeechTimeline(intArrayOf(14400, 2880, 0))
        assertEquals(480L, filled.relative(1, SpeechPoint(2)))
    }

    @Test fun skippedPartsSurviveRestartAndJoinExactlyOnce() {
        val track = SpeechTrack(folder.root, 3)
        val a = frames(10, 1)
        val b = frames(20, 2)
        val c = frames(30, 3)
        assertEquals(0, track.begin(0))
        assertFalse(track.append(a.copyOf(100)))
        track.prioritize(2)
        assertTrue(track.superseded(0))
        assertEquals(2, track.begin(0))
        track.finish(c)
        val buffer = ByteArray(12)
        assertEquals(12, track.read(2, 9, buffer, 0, 12) { false })
        assertArrayEquals(c.copyOfRange(9, 21), buffer)

        val resumed = SpeechTrack(folder.root, 3)
        assertEquals(0, resumed.begin(2))
        resumed.finish(a)
        assertEquals(1, resumed.begin(2))
        resumed.prioritize(0)
        assertFalse(resumed.superseded(1))
        resumed.finish(b)
        assertArrayEquals(a + b + c, File(folder.root, "track.mp3").readBytes())
        assertFalse(File(folder.root, "2.mp3").exists())
        val replay = SpeechTrack(folder.root, 3)
        assertTrue(replay.timeline.complete)
        assertEquals(-1, replay.begin(0))
        assertEquals(12, replay.read(0, (a.size + b.size + 9).toLong(), buffer, 0, 12) { false })
        assertArrayEquals(c.copyOfRange(9, 21), buffer)
        assertEquals(-1, replay.read(1, (b.size + c.size).toLong(), buffer, 0, 12) { false })
    }

    @Test fun liveReaderWaitsForBytesAndHonorsCancellation() {
        val track = SpeechTrack(folder.root, 1)
        track.begin(0)
        val waiting = CountDownLatch(1)
        val buffer = ByteArray(12)
        val task = FutureTask {
            track.read(0, 12, buffer, 0, 12) {
                waiting.countDown()
                false
            }
        }
        val reader = Thread(task).apply { isDaemon = true; start() }
        try {
            assertTrue(waiting.await(2, TimeUnit.SECONDS))
            assertFalse(task.isDone)
            val chunk = frames(10, 42)
            assertFalse(track.append(chunk))
            assertEquals(12, task.get(2, TimeUnit.SECONDS))
            assertArrayEquals(chunk.copyOfRange(12, 24), buffer)
            assertFalse(track.retryUnplayed())
            assertThrows(InterruptedIOException::class.java) {
                track.read(0, chunk.size.toLong(), buffer, 0, 12) { true }
            }
        } finally {
            reader.interrupt()
        }
    }

    @Test fun invalidOrInterruptedPartsAreNeverIndexed() {
        val track = SpeechTrack(folder.root, 2)
        for (invalid in listOf(ByteArray(0), ByteArray(144), frames(1, 0).copyOf(143))) {
            assertEquals(0, track.begin(0))
            assertThrows(IOException::class.java) { track.finish(invalid) }
        }
        assertEquals(0, track.begin(0))
        assertTrue(track.append(ByteArray(400000)))
        assertFalse(track.append(frames(1, 0)))
        assertTrue(track.retryUnplayed())
        val a = frames(10, 1)
        track.finish(a)
        val file = File(folder.root, "track.mp3")
        file.appendBytes(frames(5, 2))
        val restored = SpeechTrack(folder.root, 2)
        assertArrayEquals(a, file.readBytes())
        assertEquals(1, restored.begin(0))
    }
}
