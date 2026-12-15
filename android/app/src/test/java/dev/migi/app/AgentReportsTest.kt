package dev.migi.app

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class AgentReportsTest {
    private fun event(id: Long, body: String = "report $id") =
        AgentEvent(id, "agent.message", "codex-server", "Codex response: migi", body, Instant.EPOCH)

    @Test fun deliveredShortResponsesDoNotNeedDetailRequests() {
        val history = ReportTimeline()
        val body = "🌟".repeat(2000)
        val short = AgentReport.fromEvent(event(4, body))
        val long = AgentReport.fromEvent(event(5, "$body…"))
        history.mergeLive(listOf(long, short))
        assertEquals("migi", short.project)
        assertEquals(body, history.complete(4)?.body)
        assertNull(history.complete(5))
        assertNull(history.complete(71))
    }

    @Test fun racingPageAndLiveDeliveryRetainBestAvailableBody() {
        val history = ReportTimeline()
        val short = AgentReport.fromEvent(event(2))
        val preview = short.copy(body = "rep…", truncated = true)
        val page = ReportPage(listOf(preview, AgentReport.fromEvent(event(1))), false)
        val received = listOf(AgentReport.fromEvent(event(3)), short)
        history.mergeLive(received)
        history.addPage(page)
        assertEquals(listOf(3L, 2L, 1L), history.rows.map { it.eventID })
        assertEquals(1L, history.before)
        assertFalse(history.more)
        assertEquals(short, history.complete(2))
        val reversed = ReportTimeline()
        reversed.addPage(page)
        reversed.mergeLive(received)
        assertEquals(history.rows, reversed.rows)
    }

    @Test fun inboxRetainsOnlyRecentReportsAndCanUnsubscribe() {
        val inbox = ReportInbox()
        var updates = 0
        val subscription = inbox.subscribe { updates++ }
        inbox.receive(event(200).copy(kind = "agent.completed"))
        inbox.receive(event(201).copy(kind = "file.available"))
        for (i in 1L..21L) inbox.receive(event(i))
        subscription.close()
        inbox.receive(event(21))
        assertEquals(21, updates)
        assertEquals((21L downTo 2L).toList(), inbox.snapshot().map { it.eventID })
    }

    @Test fun backgroundOverflowReopensPagingInsteadOfSkippingAMiddlePage() {
        val history = ReportTimeline()
        history.addPage(ReportPage(listOf(AgentReport.fromEvent(event(1))), false))
        val inbox = ReportInbox()
        for (i in 2L..44L) inbox.receive(event(i))
        history.mergeLive(inbox.snapshot())
        assertTrue(history.more)
        assertEquals(25L, history.before)
    }

    @Test fun previousConnectionCannotPopulateANewInbox() {
        val previous = ReportInbox.current
        previous.receive(event(1))
        ReportInbox.reset()
        previous.receive(event(2))
        assertTrue(ReportInbox.current.snapshot().isEmpty())
    }
}
