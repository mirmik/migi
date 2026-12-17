package dev.migi.app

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

    @Test fun cancelledTransferDropsLateChunks() {
        var stale = false
        var bytes = 0
        val pipe = SpeechTransfer({ bytes += it.size; false }) { stale }
        assertFalse(pipe.receive(byteArrayOf(1, 2)))
        stale = true
        assertTrue(pipe.receive(byteArrayOf(3)))
        stale = false
        assertTrue(pipe.isCancelled())
        assertEquals(2, bytes)
    }
}
