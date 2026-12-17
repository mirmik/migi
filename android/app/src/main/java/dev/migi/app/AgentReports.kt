package dev.migi.app

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.CopyOnWriteArraySet

internal data class AgentReport(
    val eventID: Long,
    val title: String,
    val agent: String,
    val createdAt: Instant,
    val body: String,
    val truncated: Boolean,
) {
    val project: String get() = title.removePrefix("Codex response: ").ifBlank { title }

    companion object {
        const val EVENT_KIND = "agent.message"

        fun fromEvent(event: AgentEvent): AgentReport {
            // The journal appends one ellipsis after 2000 Unicode code points on overflow.
            val truncated = event.body.codePointCount(0, event.body.length) > 2000
            return AgentReport(event.id, event.title, event.agent, event.createdAt, event.body, truncated)
        }

        fun fromJson(json: JSONObject) = AgentReport(
            json.getLong("event_id"), json.getString("title"), json.getString("agent"),
            Instant.parse(json.getString("created_at")), json.getString("body"), json.optBoolean("truncated"),
        ).also { require(it.eventID > 0) }
    }
}

internal data class ReportPage(val reports: List<AgentReport>, val more: Boolean)

// Notifications and Home share already-delivered previews. No second request or disk archive.
internal class ReportInbox {
    private val latest = sortedMapOf<Long, AgentReport>(reverseOrder())
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun receive(event: AgentEvent) {
        if (event.kind != AgentReport.EVENT_KIND) return
        synchronized(latest) {
            latest[event.id] = AgentReport.fromEvent(event)
            while (latest.size > CAPACITY) latest.remove(latest.lastKey())
        }
        listeners.forEach { it() }
    }

    fun snapshot() = synchronized(latest) { latest.values.toList() }

    fun subscribe(listener: () -> Unit): AutoCloseable {
        listeners.add(listener)
        return AutoCloseable { listeners.remove(listener) }
    }

    companion object {
        const val CAPACITY = 20
        @Volatile var current = ReportInbox()
            private set

        fun reset() {
            val old = current
            current = ReportInbox()
            ReportSpeech.pairingChanged(old)
            old.listeners.forEach { it() }
        }
    }
}

internal class ReportClient(context: Context) {
    private val preferences = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
    private val credential = CredentialStore(context).load() ?: throw Unpaired()
    private val endpoint = requireNotNull(preferences.getString(MainActivity.KEY_ENDPOINT, null)).trimEnd('/')
    private val pin = requireNotNull(preferences.getString(MainActivity.KEY_CERTIFICATE_PIN, null))

    class Unpaired : Exception()
    class NotFound : Exception()

    private fun request(before: Long = 0, eventID: Long = 0): JSONObject {
        val raw = NativeQuicClient.reportRequest(endpoint, pin, credential, before, eventID)
        if (raw.startsWith("MIGI_ERROR:request returned HTTP 404")) throw NotFound()
        check(!raw.startsWith("MIGI_ERROR:"))
        return JSONObject(raw)
    }

    // Private cache namespace changes on every pairing, even on the same host.
    fun speechNamespace(): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        return hash.digest("$endpoint/$pin/$credential".toByteArray()).take(16)
            .joinToString("") { "%02x".format(it) }
    }

    fun speech(eventID: Long, part: Int, radio: String, transfer: SpeechTransfer): String =
        NativeQuicClient.reportSpeech(endpoint, pin, credential, eventID, part, radio, transfer)

    fun list(before: Long): ReportPage {
        val page = request(before = before)
        val items = page.getJSONArray("reports")
        val reports = List(items.length()) { AgentReport.fromJson(items.getJSONObject(it)) }
        val more = page.getBoolean("more")
        require(!more || reports.isNotEmpty())
        require(reports.all { before == 0L || it.eventID < before })
        return ReportPage(reports, more)
    }

    fun full(eventID: Long): AgentReport {
        require(eventID > 0)
        return AgentReport.fromJson(request(eventID = eventID)).also {
            require(!it.truncated && it.eventID == eventID)
        }
    }
}

// A newer notification may arrive while a history page is in flight.
internal class ReportTimeline {
    var rows: List<AgentReport> = emptyList()
        private set
    var more = true
        private set
    val before get() = rows.lastOrNull()?.eventID ?: 0L

    fun mergeLive(recent: List<AgentReport>) {
        if (recent.size == ReportInbox.CAPACITY && rows.isNotEmpty() &&
            recent.last().eventID > rows.first().eventID) {
            // We missed more than a window while in the background. Page from
            // this new window to avoid silently skipping the gap.
            rows = emptyList()
            more = true
        }
        merge(recent)
    }

    fun addPage(page: ReportPage) {
        merge(page.reports)
        more = page.more
    }

    private fun merge(incoming: List<AgentReport>) {
        val byID = rows.associateByTo(mutableMapOf()) { it.eventID }
        for (report in incoming) {
            val old = byID[report.eventID]
            if (old == null || (old.truncated && (!report.truncated || report.body.length > old.body.length))) {
                byID[report.eventID] = report
            }
        }
        rows = byID.values.sortedByDescending { it.eventID }
    }

    fun complete(eventID: Long): AgentReport? = rows.firstOrNull { it.eventID == eventID && !it.truncated }
}
