package dev.migi.app

import dev.migi.app.FileDownloads.Action.OPEN
import dev.migi.app.FileDownloads.Action.SAVE
import java.time.Instant
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileDownloadsTest {
    private val file = SharedFile("a", "file.pdf", "application/pdf", 100, "hash", "agent", Instant.EPOCH, Instant.MAX)
    private val queue = ArrayDeque<Runnable>()
    private val changed = mutableListOf<Pair<String, FileDownloads.Action>>()
    private val downloads = FileDownloads(Executor { queue.addLast(it) }) { id, action -> changed.add(id to action) }

    @Test fun progressFollowsTheFileAcrossRefreshesAndIsIndependentForEachAction() {
        val open = checkNotNull(downloads.start(file, OPEN))
        val save = checkNotNull(downloads.start(file, SAVE))
        val refreshed = file.copy(expiresAt = Instant.EPOCH)
        assertNull(downloads.start(refreshed, OPEN))
        open.accept(43)
        save.accept(100)
        assertEquals(0, downloads.percent(file, OPEN))
        while (queue.isNotEmpty()) queue.removeFirst().run()
        assertEquals(43, downloads.percent(refreshed, OPEN))
        assertNull(downloads.percent(file.copy(id = "b"), OPEN))
        // All bytes are present, but verification and copying can still fail.
        assertEquals(100, downloads.percent(file, SAVE))
        assertNull(downloads.start(file, SAVE))
        assertTrue(save.finish())
        assertNull(downloads.percent(file, SAVE))
        assertEquals(43, downloads.percent(file, OPEN))
        assertTrue(open.finish())
        assertNull(downloads.percent(file, OPEN))
    }

    @Test fun staleProgressAndCompletionCannotReplaceANewTransferAfterReset() {
        val previous = checkNotNull(downloads.start(file, OPEN))
        previous.accept(95)
        downloads.reset()
        val current = checkNotNull(downloads.start(file, OPEN))
        changed.clear()
        queue.removeFirst().run()
        assertFalse(previous.finish())
        assertTrue(changed.isEmpty())
        assertEquals(0, downloads.percent(file, OPEN))
        current.accept(28)
        queue.removeFirst().run()
        assertEquals(listOf(file.id to OPEN), changed)
        assertEquals(28, downloads.percent(file, OPEN))
        assertTrue(current.finish())
    }
}
