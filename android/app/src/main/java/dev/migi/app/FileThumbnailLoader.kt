package dev.migi.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import java.io.File
import java.util.concurrent.Executors

/** Loads only visible cards, with at most two requests and a bounded bitmap cache. */
internal class FileThumbnailLoader(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newFixedThreadPool(2)
    private val cache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private data class Target(val file: SharedFile, val key: String, var loaded: Boolean = false)
    private val targets = mutableMapOf<ImageView, Target>()
    private val failed = mutableSetOf<String>()
    private val pending = mutableSetOf<String>()
    private var active = false
    private var closed = false

    fun setActive(value: Boolean) {
        active = value
        if (value) pump()
    }

    fun retryFailed() {
        failed.clear()
        pump()
    }

    fun bind(view: ImageView, file: SharedFile) {
        val key = file.id + ":" + file.sha256
        if (targets[view]?.key == key) return
        val cached = cache.get(key)
        if (cached != null) view.setImageBitmap(cached) else view.setImageResource(R.drawable.ic_nav_files)
        targets[view] = Target(file, key, loaded = cached != null)
        pump()
    }

    fun unbind(view: ImageView) {
        if (targets.remove(view) != null) view.setImageDrawable(null)
    }

    // Only attached rows are targets. A completed request may warm the cache after
    // a scroll, but only the row currently bound to this file can display it.
    private fun pump() {
        if (closed || !active) return
        for ((view, target) in targets) {
            if (target.loaded) continue
            val key = target.key
            val bitmap = cache.get(key)
            if (bitmap != null) {
                view.setImageBitmap(bitmap)
                target.loaded = true
            } else if (pending.size < 2 && key !in failed && pending.add(key)) {
                val file = target.file
                executor.execute {
                    val result = runCatching { load(file) }
                    handler.post {
                        pending.remove(key)
                        if (!closed) {
                            result.onSuccess { cache.put(key, it) }.onFailure { failed.add(key) }
                            pump()
                        }
                    }
                }
            }
        }
    }

    private fun load(file: SharedFile): Bitmap {
        require(file.id.matches(Regex("[a-f0-9]{32}")) && file.sha256.matches(Regex("[a-fA-F0-9]{64}")))
        val directory = File(app.cacheDir, "file-thumbnails").apply {
            check(mkdirs() || isDirectory)
        }
        val cached = File(directory, "${file.id}-${file.sha256}.jpg")
        fun decode(path: File): Bitmap {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path.path, bounds)
            require(bounds.outWidth in 1..320 && bounds.outHeight in 1..320) { "Invalid thumbnail dimensions" }
            return requireNotNull(BitmapFactory.decodeFile(path.path)) { "Invalid thumbnail" }
        }
        if (cached.isFile) {
            val bitmap = runCatching { decode(cached) }.getOrNull()
            if (bitmap != null) { cached.setLastModified(System.currentTimeMillis()); return bitmap }
            cached.delete()
        }
        val temporary = File.createTempFile("thumb-", ".tmp", directory)
        try {
            FileExchangeClient(app).downloadThumbnail(file, temporary)
            val bitmap = decode(temporary)
            check(temporary.renameTo(cached)) { "Cannot cache thumbnail" }
            // Only compact JPEGs live here; interrupted requests use .tmp files.
            directory.listFiles()?.filter { it.extension == "jpg" }
                ?.sortedByDescending { it.lastModified() }
                ?.drop(128)?.forEach(File::delete)
            return bitmap
        } finally { temporary.delete() }
    }

    override fun close() {
        closed = true
        targets.clear()
        cache.evictAll()
        executor.shutdownNow()
    }
}
