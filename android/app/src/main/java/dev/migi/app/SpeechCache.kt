package dev.migi.app

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest

// All mutations (including eviction) are serialized with synthesis on ReportSpeech.worker.
internal class SpeechCache(context: Context, private val run: SpeechRun) {
    private val root = File(context.cacheDir, DIRECTORY)
    private val key = "${run.client.speechNamespace()}-${run.eventID}-" + if (run.radio) "radio" else "original"
    private val directory = File(root, key)
    private val plan = File(directory, "plan.json")

    fun prepare() {
        if (plan.isFile && plan.length() in 1..65536) {
            val cached = runCatching { load(plan.readText()) }.getOrNull()
            if (cached != null && cached.timeline.complete) {
                run.track = cached
                prune()
                return
            }
        }
        val raw = run.client.speech(run.eventID, -1, if (run.radio) "prepare" else "", SpeechTransfer { run.stale() })
        if (raw.startsWith("MIGI_ERROR:")) {
            val message = when {
                !run.radio -> speechError(raw)
                "HTTP 503" in raw -> "Модель занята. Попробуйте позже или нажмите «Слушать»."
                "HTTP 413" in raw -> "Для радиоверсии текст слишком длинный. Доступно обычное чтение."
                else -> "Не удалось подготовить радиоверсию. Можно послушать оригинал."
            }
            throw SpeechException(message)
        }
        run.track = load(raw)
        val tmp = File(directory, "plan.tmp")
        tmp.writeText(raw)
        if (!tmp.renameTo(plan)) throw IOException("Cannot save speech plan")
        prune()
    }

    private fun load(raw: String): SpeechTrack {
        val json = JSONObject(raw)
        val list = json.getJSONArray("paragraphs")
        require(list.length() in 1..1024)
        val paragraphs = List(list.length()) { list.getInt(it) }
        val revision = if (run.radio) json.getString("radio") else ""
        require(!run.radio || revision.matches(Regex("[a-f0-9]{32}")))
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .take(16).joinToString("") { "%02x".format(it) }
        val folder = File(directory, digest)
        if (!folder.isDirectory) directory.listFiles()?.filter { it.isDirectory }?.forEach { it.deleteRecursively() }
        val track = SpeechTrack(folder, paragraphs.size)
        run.revision = revision
        run.paragraphs = paragraphs
        directory.setLastModified(System.currentTimeMillis())
        return track
    }

    fun prune() {
        var bytes = directory.walk().filter { it.isFile }.sumOf { it.length() }
        root.listFiles()?.filter { it != directory }?.sortedByDescending { it.lastModified() }
            ?.forEachIndexed { index, item ->
                bytes += item.walk().filter { it.isFile }.sumOf { it.length() }
                if (index >= 31 || bytes > 96L * 1024 * 1024) item.deleteRecursively()
            }
    }

    companion object {
        const val DIRECTORY = "report-audio-v1"
    }
}
