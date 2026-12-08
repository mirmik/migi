package dev.migi.app

import android.util.JsonReader
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.Locale

internal object GlbViewerPolicy {
    const val CACHE_DIRECTORY = "glb-viewer"
    const val FILE_PREFIX = "view-"
    const val FILE_SUFFIX = ".glb"
    private const val JSON_OFFSET = 20

    fun isSupported(name: String, mime: String): Boolean =
        when (mime.substringBefore(';').trim().lowercase(Locale.ROOT)) {
            "model/gltf-binary" -> true
            "", "application/octet-stream" -> name.endsWith(FILE_SUFFIX, ignoreCase = true)
            else -> false
        }

    fun resolveViewerFile(cacheDirectory: File, rawPath: String?): File? {
        if (rawPath.isNullOrBlank()) return null
        return runCatching {
            val root = File(cacheDirectory, CACHE_DIRECTORY).canonicalFile
            File(rawPath).canonicalFile.takeIf {
                it.isFile && it.parentFile == root &&
                    it.name.startsWith(FILE_PREFIX) && it.name.endsWith(FILE_SUFFIX)
            }
        }.getOrNull()
    }

    fun mapModel(file: File): ByteBuffer = file.inputStream().channel.use { channel ->
        val size = channel.size()
        require(size in JSON_OFFSET..FileExchangeClient.MAX_FILE_BYTES) { "Invalid GLB size" }
        channel.map(FileChannel.MapMode.READ_ONLY, 0, size).order(ByteOrder.LITTLE_ENDIAN).apply {
            require(getInt(0) == 0x46546C67 && getInt(4) == 2 && getInt(8).toLong() == size) {
                "Invalid GLB 2.0 header"
            }
            val jsonSize = getInt(12)
            require(jsonSize > 0 && jsonSize % 4 == 0 && jsonSize <= size - JSON_OFFSET && getInt(16) == 0x4E4F534A) {
                "Invalid GLB JSON chunk"
            }
        }
    }

    fun requireEmbeddedResources(file: File) {
        file.inputStream().use { input ->
            input.channel.position(JSON_OFFSET.toLong())
            JsonReader(input.reader(Charsets.UTF_8)).use { json ->
                json.beginObject()
                while (json.hasNext()) {
                    if (json.nextName() in RESOURCE_ARRAYS) {
                        json.beginArray()
                        while (json.hasNext()) {
                            json.beginObject()
                            while (json.hasNext()) {
                                if (json.nextName() == "uri") {
                                    require(json.nextString().startsWith("data:")) { "GLB uses external resources" }
                                } else {
                                    json.skipValue()
                                }
                            }
                            json.endObject()
                        }
                        json.endArray()
                    } else {
                        json.skipValue()
                    }
                }
                json.endObject()
            }
        }
    }

    private val RESOURCE_ARRAYS = setOf("buffers", "images")
}

internal fun SharedFile.isViewableGlb(): Boolean = GlbViewerPolicy.isSupported(name, mime)
