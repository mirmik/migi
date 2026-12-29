package dev.migi.app

import java.util.concurrent.Executor
import java.util.function.IntConsumer

/** Main-thread state. Only accept() is called from the native transfer thread. */
internal class FileDownloads(private val main: Executor, private val changed: (String, Action) -> Unit) {
    enum class Action { OPEN, SAVE }

    private val active = mutableMapOf<Pair<String, Action>, Transfer>()

    fun start(file: SharedFile, action: Action): Transfer? {
        val key = file.id to action
        if (key in active) return null
        val transfer = Transfer(key)
        active[key] = transfer
        changed(file.id, action)
        return transfer
    }

    fun percent(file: SharedFile, action: Action): Int? = active[file.id to action]?.percent

    fun reset() = active.clear()

    inner class Transfer(private val key: Pair<String, Action>) : IntConsumer {
        var percent = 0
            private set

        override fun accept(value: Int) {
            main.execute {
                if (active[key] === this) {
                    percent = value
                    changed(key.first, key.second)
                }
            }
        }

        fun finish(): Boolean {
            // A re-pair may already have started another transfer for this file.
            if (!active.remove(key, this)) return false
            changed(key.first, key.second)
            return true
        }
    }
}
