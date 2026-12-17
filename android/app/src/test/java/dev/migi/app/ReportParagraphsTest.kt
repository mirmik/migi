package dev.migi.app

import org.junit.Assert.*
import org.junit.Test

class ReportParagraphsTest {
    @Test fun skippedBlocksHaveNoTargetAndDoNotShiftLaterParagraphs() {
        val visible = listOf("Заголовок", "https://example.com", "✅", "Формула \\(\\pi\\)", "Конец")
        assertEquals(listOf(1, 0, 0, 2, 3), speechBlockNumbers(visible.map(::hasSpeech), 3))
    }

    @Test fun preferExactBlockCountAndDoNotGuessIfAmbiguous() {
        val visible = listOf(true, false, true)
        assertEquals(listOf(1, 2, 3), speechBlockNumbers(visible, 3))
        assertTrue(speechBlockNumbers(visible, 1).isEmpty())
        assertTrue(speechBlockNumbers(visible, 4).isEmpty())
    }

    @Test fun hashOnlyAndDeletedBlocksAreSilent() {
        assertFalse(hasSpeech("f".repeat(40)))
        assertFalse(hasSpeech("~~отменено~~"))
        assertTrue(hasSpeech("Новая версия 2.0"))
    }
}
