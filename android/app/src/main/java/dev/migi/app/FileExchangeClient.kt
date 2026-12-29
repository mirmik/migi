package dev.migi.app

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import org.json.JSONArray
import org.json.JSONObject

data class SharedFile(
    val id: String,
    val name: String,
    val mime: String,
    val size: Long,
    val sha256: String,
    val source: String,
    val createdAt: Instant,
    val expiresAt: Instant,
)

internal class FileExchangeClient(private val context: Context, private val progress: FileTransferProgress? = null) {
    private val preferences = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)

    fun list(): List<SharedFile> {
        val config = config()
        return parseList(
            checkResponse(
                NativeQuicClient.listSharedFiles(
                    config.endpoint,
                    config.pin,
                    config.credential,
                ),
            ),
        )
    }

    fun upload(uri: Uri): SharedFile {
        val config = config()
        val name = displayName(uri)
        progress?.prepare(name)
        val mime = context.contentResolver.getType(uri) ?: "application/octet-stream"
        val directory = File(context.cacheDir, "file-uploads").apply {
            check(mkdirs() || isDirectory) { "Failed to create upload cache" }
        }
        val temporary = File.createTempFile("upload-", ".tmp", directory)
        try {
            context.contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Cannot open shared file" }
                FileOutputStream(temporary).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_FILE_BYTES) { "File exceeds ${MAX_FILE_BYTES / (1024 * 1024)} MiB" }
                        output.write(buffer, 0, read)
                        progress?.prepared = total
                    }
                    output.fd.sync()
                }
            }
            require(temporary.length() > 0) { "Cannot share an empty file" }
            ParcelFileDescriptor.open(temporary, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                return parseFile(
                    JSONObject(
                        checkResponse(
                            withProgress(name, descriptor, temporary.length()) {
                                NativeQuicClient.uploadSharedFile(
                                    config.endpoint,
                                    config.pin,
                                    config.credential,
                                    name,
                                    mime,
                                    descriptor.fd,
                                    temporary.length(),
                                )
                            },
                        ),
                    ),
                )
            }
        } finally {
            temporary.delete()
        }
    }

    fun download(file: SharedFile, destination: Uri) {
        val temporary = downloadVerified(
            file = file,
            directoryName = "file-downloads",
            prefix = "download-",
            suffix = ".tmp",
            maxBytes = file.size,
        )
        try {
            temporary.inputStream().use { input ->
                context.contentResolver.openOutputStream(destination, "wt").use { output ->
                    requireNotNull(output) { "Cannot open download destination" }
                    input.copyTo(output, 64 * 1024)
                    output.flush()
                }
            }
        } finally {
            temporary.delete()
        }
    }

    fun downloadForViewing(file: SharedFile): File {
        require(file.isViewableHTML()) { "Only HTML files can be opened in Migi" }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(context.cacheDir, HtmlViewerPolicy.CACHE_DIRECTORY)
            .listFiles()
            ?.filter {
                it.name.startsWith(HtmlViewerPolicy.FILE_PREFIX) &&
                    it.name.endsWith(".html") && it.lastModified() < cutoff
            }
            ?.forEach(File::delete)
        return downloadVerified(
            file = file,
            directoryName = HtmlViewerPolicy.CACHE_DIRECTORY,
            prefix = HtmlViewerPolicy.FILE_PREFIX,
            suffix = ".html",
            maxBytes = HtmlViewerPolicy.MAX_HTML_BYTES,
        )
    }

    fun downloadImageForViewing(file: SharedFile): File {
        require(file.isViewableImage()) { "Unsupported image format" }
        // Keep recent files for viewers that are still open or being recreated.
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(context.cacheDir, ImageViewerPolicy.CACHE_DIRECTORY).listFiles()
            ?.filter { it.name.startsWith(ImageViewerPolicy.FILE_PREFIX) && it.lastModified() < cutoff }
            ?.forEach(File::delete)
        return downloadVerified(
            file = file,
            directoryName = ImageViewerPolicy.CACHE_DIRECTORY,
            prefix = ImageViewerPolicy.FILE_PREFIX,
            suffix = ImageViewerPolicy.FILE_SUFFIX,
            maxBytes = ImageViewerPolicy.MAX_IMAGE_BYTES,
        )
    }

    fun downloadPdfForViewing(file: SharedFile): File {
        require(file.isViewablePdf()) { "Unsupported PDF format" }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(context.cacheDir, PdfViewerPolicy.CACHE_DIRECTORY).listFiles()
            ?.filter { it.name.startsWith(PdfViewerPolicy.FILE_PREFIX) && it.lastModified() < cutoff }
            ?.forEach(File::delete)
        return downloadVerified(
            file = file,
            directoryName = PdfViewerPolicy.CACHE_DIRECTORY,
            prefix = PdfViewerPolicy.FILE_PREFIX,
            suffix = PdfViewerPolicy.FILE_SUFFIX,
            maxBytes = PdfViewerPolicy.MAX_PDF_BYTES,
        )
    }

    fun downloadGlbForViewing(file: SharedFile): File {
        require(file.isViewableGlb()) { "Unsupported 3D model format" }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(context.cacheDir, GlbViewerPolicy.CACHE_DIRECTORY).listFiles()
            ?.filter { it.name.startsWith(GlbViewerPolicy.FILE_PREFIX) && it.lastModified() < cutoff }
            ?.forEach(File::delete)
        return downloadVerified(
            file = file,
            directoryName = GlbViewerPolicy.CACHE_DIRECTORY,
            prefix = GlbViewerPolicy.FILE_PREFIX,
            suffix = GlbViewerPolicy.FILE_SUFFIX,
            maxBytes = MAX_FILE_BYTES,
        )
    }

    fun downloadMediaForViewing(file: SharedFile): File {
        val suffix = when {
            file.isViewableMp4() -> SharedMediaViewerPolicy.VIDEO_SUFFIX
            file.isPlayableAudio() -> SharedMediaViewerPolicy.AUDIO_SUFFIX
            else -> error("Unsupported media format")
        }
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
        File(context.cacheDir, SharedMediaViewerPolicy.CACHE_DIRECTORY).listFiles()
            ?.filter {
                SharedMediaViewerPolicy.isViewerName(it.name) && it.lastModified() < cutoff
            }
            ?.forEach(File::delete)
        return downloadVerified(
            file = file,
            directoryName = SharedMediaViewerPolicy.CACHE_DIRECTORY,
            prefix = SharedMediaViewerPolicy.FILE_PREFIX,
            suffix = suffix,
            maxBytes = MAX_FILE_BYTES,
        )
    }

    fun downloadThumbnail(file: SharedFile, destination: File) {
        require(file.isViewableImage()) { "Unsupported image format" }
        val config = config()
        ParcelFileDescriptor.open(destination, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE).use { descriptor ->
            val verified = JSONObject(checkResponse(NativeQuicClient.downloadSharedFile(
                config.endpoint, config.pin, config.credential, file.id, descriptor.fd,
                256L * 1024, thumbnail = true,
            )))
            // The native client verifies the derived JPEG against the response
            // length and digest received over the pinned connection.
            require(verified.getLong("bytes") == destination.length()) { "Thumbnail length mismatch" }
        }
    }

    private fun downloadVerified(
        file: SharedFile,
        directoryName: String,
        prefix: String,
        suffix: String,
        maxBytes: Long,
    ): File {
        require(file.size > 0) { "Invalid shared file size" }
        require(file.size <= maxBytes) {
            "File exceeds ${maxBytes / (1024 * 1024)} MiB viewer limit"
        }
        val config = config()
        val directory = File(context.cacheDir, directoryName).apply {
            check(mkdirs() || isDirectory) { "Failed to create download cache" }
        }
        val temporary = File.createTempFile(prefix, suffix, directory)
        return try {
            ParcelFileDescriptor.open(
                temporary,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE,
            ).use { descriptor ->
                val verified = JSONObject(checkResponse(
                    withProgress(file.name, descriptor, file.size) {
                        NativeQuicClient.downloadSharedFile(
                            config.endpoint,
                            config.pin,
                            config.credential,
                            file.id,
                            descriptor.fd,
                            maxBytes,
                        )
                    },
                ))
                require(verified.getLong("bytes") == file.size) { "Downloaded size differs from metadata" }
                require(verified.getString("sha256").equals(file.sha256, ignoreCase = true)) {
                    "Downloaded digest differs from metadata"
                }
            }
            require(temporary.length() == file.size) { "Downloaded size differs from metadata" }
            temporary
        } catch (error: Throwable) {
            temporary.delete()
            throw error
        }
    }

    private fun withProgress(name: String, fd: ParcelFileDescriptor, size: Long, block: () -> String): String =
        progress?.transfer(name, fd, size, block) ?: block()

    private fun config(): Config {
        val endpoint = preferences.getString(MainActivity.KEY_ENDPOINT, null)
            ?.trimEnd('/')
            ?.takeIf { it.startsWith("https://") }
            ?: error("Migi server is not configured")
        val pin = preferences.getString(MainActivity.KEY_CERTIFICATE_PIN, null)
            ?.takeIf { it.isNotBlank() }
            ?: error("Server certificate pin is not configured")
        val credential = CredentialStore(context).load() ?: error("Device is not paired")
        return Config(endpoint, pin, credential)
    }

    private fun displayName(uri: Uri): String {
        val queried = context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
        return (queried ?: uri.lastPathSegment ?: "shared-file")
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .trim()
            .take(255)
            .takeIf { it.isNotEmpty() }
            ?: "shared-file"
    }

    private data class Config(val endpoint: String, val pin: String, val credential: String)

    companion object {
        const val MAX_FILE_BYTES = 100L * 1024 * 1024

        fun checkResponse(response: String): String {
            check(!response.startsWith("MIGI_ERROR:")) {
                response.removePrefix("MIGI_ERROR:")
            }
            return response
        }

        private fun parseList(response: String): List<SharedFile> {
            val array = JSONArray(response)
            return buildList {
                for (index in 0 until array.length()) {
                    add(parseFile(array.getJSONObject(index)))
                }
            }
        }

        private fun parseFile(json: JSONObject) = SharedFile(
            id = json.getString("id"),
            name = json.getString("name"),
            mime = json.getString("mime"),
            size = json.getLong("size"),
            sha256 = json.getString("sha256"),
            source = json.getString("source"),
            createdAt = Instant.parse(json.getString("created_at")),
            expiresAt = Instant.parse(json.getString("expires_at")),
        )
    }
}

internal fun SharedFile.isViewableHTML(): Boolean {
    val normalizedMime = mime.substringBefore(';').trim()
    return normalizedMime.equals("text/html", ignoreCase = true) ||
        name.endsWith(".html", ignoreCase = true) ||
        name.endsWith(".htm", ignoreCase = true)
}
