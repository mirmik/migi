package dev.migi.app

import java.io.InterruptedIOException
import org.junit.Assert.*
import org.junit.Test

class ReportSpeechTest {
    @Test fun bookmarkCannotSwitchBetweenOriginalAndAdaptation() {
        val original = requireNotNull(SpeechBookmark.parse("42/3", 42))
        assertEquals(3, original.resume("", 5))
        assertEquals(0, original.resume("abc", 5))
        assertNull(SpeechBookmark.parse("42/3/abc", 41))
        val radio = requireNotNull(SpeechBookmark.parse("42/3/abc", 42))
        assertTrue(radio.radio)
        assertEquals(0, radio.resume("", 5))
        assertEquals(0, radio.resume("def", 5))
        assertEquals(0, radio.resume("abc", 3))
        assertEquals(3, radio.resume("abc", 5))
    }

    @Test fun paragraphNavigationSkipsInternalSplits() {
        val map = listOf(1, 1, 2, 2, 2, 3)
        assertEquals(5, paragraphTarget(map, 3, 1))
        assertEquals(0, paragraphTarget(map, 4, -1))
        assertEquals(2, paragraphTarget(map, 5, -1))
        assertNull(paragraphTarget(map, 1, -1))
        assertNull(paragraphTarget(map, 5, 1))
    }

    @Test fun bufferedAudioEndsOnlyAfterAllChunks() {
        val pipe = SpeechTransfer { false }
        assertFalse(pipe.receive(byteArrayOf(1, 2)))
        assertFalse(pipe.receive(byteArrayOf(3)))
        pipe.finish(null)
        assertArrayEquals(byteArrayOf(1, 2), pipe.take())
        assertArrayEquals(byteArrayOf(3), pipe.take())
        assertTrue(pipe.take().isEmpty())
    }

    @Test fun interruptedStreamIsNotCleanEof() {
        val pipe = SpeechTransfer { false }
        pipe.finish(SpeechException("busy"))
        assertThrows(SpeechException::class.java) { pipe.take() }
    }

    @Test fun replacementDropsEvenBufferedAudio() {
        var stale = false
        val pipe = SpeechTransfer { stale }
        pipe.receive(byteArrayOf(1))
        stale = true
        assertThrows(InterruptedIOException::class.java) { pipe.take() }
        assertTrue(pipe.receive(byteArrayOf(2)))
    }
}
