package dev.migi.app

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class EventDeliveryTest {
    private val event = AgentEvent(1, "pager.message", "agent", "Title", "Text", Instant.EPOCH)

    @Test
    fun backlogUpdatesStateWithoutDelayingTheNextLiveAlert() {
        val actions = mutableListOf<String>()
        val events = listOf(event.copy(replay = true), event.copy(id = 2))
        for (incoming in events) {
            incoming.deliver(
                accept = { actions.add("accept ${it.id}") },
                notify = { actions.add("notify ${it.id}") },
            )
        }
        assertEquals(listOf("accept 1", "accept 2", "notify 2"), actions)
    }

    @Test
    fun rejectedLiveEventDoesNotAlert() {
        event.deliver(accept = { false }, notify = { error("unexpected notification") })
    }

    @Test
    fun storageFailureDuringReplayPropagatesToStream() {
        assertThrows(IllegalStateException::class.java) {
            event.copy(replay = true).deliver(accept = { error("storage failed") }, notify = {})
        }
    }
}
