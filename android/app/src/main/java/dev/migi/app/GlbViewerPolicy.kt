package dev.migi.app

import com.fasterxml.jackson.core.JsonFactory
import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.core.JsonToken
import com.fasterxml.jackson.core.StreamReadConstraints
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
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

    // PRIVATE permits copy-on-write edits to the JSON without changing the verified
    // download or allocating a second copy of the binary geometry and textures.
    fun mapModel(file: File): ByteBuffer = FileChannel.open(file.toPath(), READ, WRITE).use { channel ->
        val size = channel.size()
        require(size in JSON_OFFSET..FileExchangeClient.MAX_FILE_BYTES) { "Invalid GLB size" }
        channel.map(FileChannel.MapMode.PRIVATE, 0, size).order(ByteOrder.LITTLE_ENDIAN).apply {
            require(getInt(0) == 0x46546C67 && getInt(4) == 2 && getInt(8).toLong() == size) {
                "Invalid GLB 2.0 header"
            }
            val jsonSize = getInt(12)
            require(jsonSize > 0 && jsonSize % 4 == 0 && jsonSize <= size - JSON_OFFSET && getInt(16) == 0x4E4F534A) {
                "Invalid GLB JSON chunk"
            }
            val json = duplicate()
            json.position(JSON_OFFSET)
            json.limit(JSON_OFFSET + jsonSize)
            prepareJson(json.slice())
        }.asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN)
    }

    private val jsonFactory = JsonFactory.builder()
        .disable(JsonFactory.Feature.CHARSET_DETECTION)
        .streamReadConstraints(StreamReadConstraints.builder()
            .maxStringLength(FileExchangeClient.MAX_FILE_BYTES.toInt()).build())
        .build()

    private fun prepareJson(bytes: ByteBuffer) {
        val input = object : InputStream() {
            override fun read(): Int = if (bytes.hasRemaining()) bytes.get().toInt() and 255 else -1

            override fun read(dst: ByteArray, offset: Int, length: Int): Int {
                if (!bytes.hasRemaining() && length > 0) return -1
                val count = minOf(length, bytes.remaining())
                bytes.get(dst, offset, count)
                return count
            }
        }
        jsonFactory.createParser(input).use { json ->
            json.nextToken()
            json.fields { key ->
                when (key) {
                    "buffers", "images" -> json.objectArray { field ->
                        if (field == "uri") {
                            require(json.currentToken() == JsonToken.VALUE_STRING && json.text.startsWith("data:")) {
                                "GLB uses external resources"
                            }
                        }
                    }
                    "meshes" -> json.objectArray { meshField ->
                        if (meshField == "primitives") json.objectArray { field ->
                            if (field == "attributes") json.filterAttributes(bytes)
                        }
                    }
                }
            }
            require(json.nextToken() == null) { "Trailing data in GLB JSON" }
        }
    }

    private inline fun JsonParser.fields(visit: (String) -> Unit) {
        require(currentToken() == JsonToken.START_OBJECT)
        while (nextToken() != JsonToken.END_OBJECT) {
            val key = currentName()
            nextToken()
            visit(key)
            skipChildren()
        }
    }

    private inline fun JsonParser.objectArray(visit: (String) -> Unit) {
        require(currentToken() == JsonToken.START_ARRAY)
        while (nextToken() != JsonToken.END_ARRAY) fields(visit)
    }

    // Filament 1.75 can segfault in createRenderable after rejecting a custom
    // vertex semantic. Blank only those fields, keeping all GLB offsets intact.
    private fun JsonParser.filterAttributes(bytes: ByteBuffer) {
        require(currentToken() == JsonToken.START_OBJECT)
        val first = currentTokenLocation().byteOffset.toInt() + 1
        var previousEnd = first
        var kept = false
        while (nextToken() != JsonToken.END_OBJECT) {
            val start = currentTokenLocation().byteOffset.toInt()
            val custom = currentName().startsWith('_')
            require(nextToken() == JsonToken.VALUE_NUMBER_INT)
            val end = currentLocation().byteOffset.toInt()
            // Erase each custom field with its preceding comma. If leading
            // fields were erased, also remove the comma before the first survivor.
            if (custom || (!kept && previousEnd != first)) {
                val eraseEnd = if (custom) end else start
                for (i in previousEnd until eraseEnd) bytes.put(i, ' '.code.toByte())
            }
            if (!custom) kept = true
            previousEnd = end
        }
        require(kept) { "GLB primitive has no standard attributes" }
    }
}

internal fun SharedFile.isViewableGlb(): Boolean = GlbViewerPolicy.isSupported(name, mime)
