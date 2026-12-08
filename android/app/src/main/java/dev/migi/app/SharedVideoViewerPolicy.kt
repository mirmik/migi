package dev.migi.app

import java.io.File
import java.util.Locale

internal object SharedVideoViewerPolicy {
    const val CACHE_DIRECTORY = "video-viewer"
    const val FILE_PREFIX = "view-"
    const val FILE_SUFFIX = ".mp4"

    fun isSupported(name: String, mime: String): Boolean =
        when (mime.substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "video/mp4" -> true
            "", "application/mp4", "application/octet-stream" -> name.endsWith(FILE_SUFFIX, ignoreCase = true)
            else -> false
        }

    fun resolveViewerFile(cacheDirectory: File, rawPath: String?): File? {
        if (rawPath.isNullOrBlank()) return null
        return runCatching {
            val root = File(cacheDirectory, CACHE_DIRECTORY).canonicalFile
            File(rawPath).canonicalFile.takeIf {
                it.isFile && it.parentFile == root &&
                    it.name.startsWith(FILE_PREFIX) && it.name.endsWith(FILE_SUFFIX) &&
                    it.length() in 1..FileExchangeClient.MAX_FILE_BYTES
            }
        }.getOrNull()
    }
}

internal fun SharedFile.isViewableMp4(): Boolean = SharedVideoViewerPolicy.isSupported(name, mime)
