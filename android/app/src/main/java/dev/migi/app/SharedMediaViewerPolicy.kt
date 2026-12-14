package dev.migi.app

import java.io.File
import java.util.Locale

internal object SharedMediaViewerPolicy {
    const val CACHE_DIRECTORY = "video-viewer"
    const val FILE_PREFIX = "view-"
    const val VIDEO_SUFFIX = ".mp4"

    fun isVideo(name: String, mime: String): Boolean =
        when (mime.substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "video/mp4" -> true
            "", "application/mp4", "application/octet-stream" -> name.endsWith(VIDEO_SUFFIX, ignoreCase = true)
            else -> false
        }

    const val AUDIO_SUFFIX = ".audio"
    private val audioExtensions = setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus", "amr")
    private val audioTypes = setOf(
        "audio/mpeg", "audio/mp3", "audio/mp4", "audio/m4a", "audio/x-m4a", "audio/aac", "audio/aacp",
        "audio/wav", "audio/wave", "audio/x-wav", "audio/flac", "audio/x-flac", "audio/ogg",
        "audio/opus", "audio/amr", "audio/amr-wb", "audio/webm",
    )

    fun isAudio(name: String, mime: String): Boolean {
        val type = mime.substringBefore(';').trim().lowercase(Locale.ROOT)
        val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        return when (type) {
            "", "application/octet-stream" -> extension in audioExtensions
            "application/mp4" -> extension == "m4a"
            "application/ogg" -> extension in setOf("ogg", "oga", "opus")
            else -> type in audioTypes
        }
    }

    fun isViewerName(name: String): Boolean =
        name.startsWith(FILE_PREFIX) && (name.endsWith(VIDEO_SUFFIX) || name.endsWith(AUDIO_SUFFIX))

    fun resolveViewerFile(cacheDirectory: File, rawPath: String?): File? {
        if (rawPath.isNullOrBlank()) return null
        return runCatching {
            val root = File(cacheDirectory, CACHE_DIRECTORY).canonicalFile
            File(rawPath).canonicalFile.takeIf {
                it.isFile && it.parentFile == root &&
                    isViewerName(it.name) &&
                    it.length() in 1..FileExchangeClient.MAX_FILE_BYTES
            }
        }.getOrNull()
    }
}

internal fun SharedFile.isViewableMp4(): Boolean = SharedMediaViewerPolicy.isVideo(name, mime)

internal fun SharedFile.isPlayableAudio(): Boolean = SharedMediaViewerPolicy.isAudio(name, mime)
