package dev.migi.app

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import android.provider.Settings
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import kotlin.concurrent.thread
import org.json.JSONObject

class ReleaseInstaller(private val context: Context) {
    fun download(artifactID: String, onComplete: (Result<Unit>) -> Unit): Boolean {
        val transfer = synchronized(downloadLock) {
            if (activeDownload != null) return false
            NativeReleaseDownload(artifactID).also { activeDownload = it }
        }
        thread(name = "migi-release-download") {
            val result = runCatching {
                ReleaseRepository(context).use { repository ->
                    download(repository, transfer)
                }
            }
            synchronized(downloadLock) { activeDownload = null }
            ReleaseChanges.publish()
            onComplete(result)
        }
        return true
    }

    fun cancelDownload(artifactID: String) {
        synchronized(downloadLock) {
            activeDownload?.takeIf { it.artifactID == artifactID }?.cancel()
        }
        ReleaseChanges.publish()
    }

    private fun download(repository: ReleaseRepository, transfer: NativeReleaseDownload) {
        val artifactID = transfer.artifactID
        val release = synchronized(downloadLock) {
            checkCancellation(transfer)
            requireNotNull(repository.findRelease(artifactID)) { "Unknown release" }.also {
                check(it.state in DOWNLOADABLE_STATES && it.tempPath == null) {
                    "Release is no longer available for download"
                }
                repository.updateState(artifactID, ReleaseRepository.STATE_DOWNLOADING)
            }
        }
        var file: File? = null
        try {
            checkCancellation(transfer)
            val connection = connection()
            val metadataResponse = NativeQuicClient.releaseMetadata(
                connection.endpoint,
                connection.pin,
                connection.credential,
                artifactID,
                transfer,
            )
            checkNativeResponse(metadataResponse)
            val metadata = parseMetadata(metadataResponse)
            check(metadata.artifactID == artifactID)
            check(metadata.packageName == release.artifact.packageName)
            check(metadata.versionCode == release.artifact.versionCode)
            check(metadata.versionName == release.artifact.versionName)
            check(metadata.size in 1..MAX_APK_BYTES)
            synchronized(downloadLock) {
                checkCancellation(transfer)
                repository.updateMetadata(artifactID, metadata)
            }
            transfer.size = metadata.size

            val destination = requireNotNull(cacheFile(artifactID)) { "Invalid release ID" }
            file = destination
            val directory = requireNotNull(destination.parentFile)
            check(directory.mkdirs() || directory.isDirectory) { "Failed to create release cache" }
            ParcelFileDescriptor.open(
                destination,
                ParcelFileDescriptor.MODE_CREATE or
                    ParcelFileDescriptor.MODE_TRUNCATE or
                    ParcelFileDescriptor.MODE_READ_WRITE,
            ).use { descriptor ->
                val downloadResponse = NativeQuicClient.downloadRelease(
                    connection.endpoint,
                    connection.pin,
                    connection.credential,
                    artifactID,
                    descriptor.fd,
                    metadata.size,
                    transfer,
                )
                checkNativeResponse(downloadResponse)
                val download = JSONObject(downloadResponse)
                check(download.getLong("bytes") == metadata.size) { "Downloaded size differs" }
                check(download.getString("sha256").equals(metadata.sha256, ignoreCase = true)) {
                    "Downloaded digest differs"
                }
            }
            verifyAPK(destination, metadata) { checkCancellation(transfer) }
            synchronized(downloadLock) {
                checkCancellation(transfer)
                repository.updateState(
                    artifactID,
                    ReleaseRepository.STATE_DOWNLOADED,
                    tempPath = destination.absolutePath,
                )
            }
        } catch (error: Exception) {
            synchronized(downloadLock) {
                file?.let(::deletePartialFile)
                val failure = if (transfer.isCancelled()) cancellationError() else error
                if (repository.findRelease(artifactID)?.state == ReleaseRepository.STATE_DOWNLOADING) {
                    repository.updateState(
                        artifactID,
                        ReleaseRepository.STATE_FAILED,
                        error = failure.message ?: failure.javaClass.simpleName,
                    )
                }
                throw failure
            }
        }
    }

    fun resetForPairing() {
        synchronized(downloadLock) {
            activeDownload?.cancel()
            ReleaseRepository(context).use { it.resetForPairing() }
        }
    }

    private fun checkCancellation(transfer: NativeReleaseDownload) {
        if (transfer.isCancelled()) throw cancellationError()
    }

    private fun cancellationError() = CancellationException(context.getString(R.string.release_download_cancelled))

    private fun cacheFile(artifactID: String): File? =
        artifactID.takeIf(ARTIFACT_ID::matches)?.let { File(context.cacheDir, "releases/$it.apk") }

    private fun deletePartialFile(file: File) {
        if (!file.delete() && file.exists()) Log.w("MigiRelease", "Could not delete partial APK")
    }

    private fun reconcileDownloads(repository: ReleaseRepository) {
        synchronized(downloadLock) {
            for (release in repository.listReleases()) {
                val artifactID = release.artifact.id
                if (release.state == ReleaseRepository.STATE_DOWNLOADING &&
                    artifactID != activeDownload?.artifactID
                ) {
                    cacheFile(artifactID)?.let(::deletePartialFile)
                    repository.updateState(
                        artifactID,
                        ReleaseRepository.STATE_FAILED,
                        error = context.getString(R.string.release_download_interrupted),
                    )
                }
            }
        }
    }

    fun install(activity: Activity, artifactID: String, onComplete: (Result<Unit>) -> Unit) {
        val result = ReleaseRepository(context).use { repository ->
            runCatching {
                check(context.packageManager.canRequestPackageInstalls()) {
                    "Allow Migi to install apps from this source first"
                }
                val release = requireNotNull(repository.findRelease(artifactID))
                val path = requireNotNull(release.tempPath) { "Download the APK first" }
                val metadata = release.toMetadata()
                val file = File(path)
                verifyAPK(file, metadata)

                val installer = context.packageManager.packageInstaller
                val resumableSession = release.sessionID?.takeIf { expected ->
                    installer.mySessions.any { it.sessionId == expected }
                }
                val sessionID = resumableSession ?: installer.createSession(
                    PackageInstaller.SessionParams(
                        PackageInstaller.SessionParams.MODE_FULL_INSTALL,
                    ).apply {
                        setAppPackageName(metadata.packageName)
                        setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                    },
                )
                installer.openSession(sessionID).use { session ->
                    if (resumableSession == null) {
                        FileInputStream(file).use { input ->
                            session.openWrite("base.apk", 0, file.length()).use { output ->
                                input.copyTo(output)
                                session.fsync(output)
                            }
                        }
                    }
                    repository.updateState(
                        artifactID,
                        ReleaseRepository.STATE_INSTALLING,
                        tempPath = path,
                        sessionID = sessionID,
                    )
                    foregroundActivity = activity
                    session.commit(statusReceiver(artifactID, sessionID).intentSender)
                }
            }
        }
        onComplete(result)
    }

    fun reconcileSessions() {
        ReleaseRepository(context).use { repository ->
            reconcileDownloads(repository)
            val installer = context.packageManager.packageInstaller
            val owned = installer.mySessions.associateBy { it.sessionId }
            val releases = repository.listReleases()
            val referenced = releases.mapNotNull { it.sessionID }.toSet()
            for (session in owned.values) {
                if (session.sessionId !in referenced) {
                    runCatching { installer.abandonSession(session.sessionId) }
                }
            }
            for (release in releases.filter { it.state == ReleaseRepository.STATE_INSTALLING }) {
                val sessionID = release.sessionID
                if (sessionID == null || sessionID !in owned) {
                    val installed = runCatching {
                        context.packageManager.getPackageInfo(release.artifact.packageName, 0)
                    }.getOrNull()
                    if (installed != null && installed.longVersionCode >= release.artifact.versionCode) {
                        release.tempPath?.let { File(it).delete() }
                        repository.updateState(release.artifact.id, ReleaseRepository.STATE_INSTALLED)
                    } else {
                        repository.updateState(
                            release.artifact.id,
                            ReleaseRepository.STATE_FAILED,
                            tempPath = release.tempPath,
                            error = "Installer session disappeared; tap Install to retry",
                        )
                    }
                }
            }
        }
    }

    fun unknownSourcesSettingsIntent(): Intent = Intent(
        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
        android.net.Uri.parse("package:${context.packageName}"),
    )

    private fun verifyAPK(file: File, metadata: ReleaseMetadata, checkCancellation: () -> Unit = {}) {
        check(file.isFile && file.length() == metadata.size) { "APK size differs" }
        check(file.sha256(checkCancellation).equals(metadata.sha256, ignoreCase = true)) { "APK digest differs" }
        checkCancellation()
        val packageInfo = requireNotNull(
            context.packageManager.getPackageArchiveInfo(
                file.absolutePath,
                PackageManager.PackageInfoFlags.of(0),
            ),
        ) { "Android could not parse APK" }
        check(packageInfo.packageName == metadata.packageName) { "APK package differs" }
        check(packageInfo.longVersionCode == metadata.versionCode) { "APK version differs" }
    }

    private fun parseMetadata(raw: String): ReleaseMetadata {
        val json = JSONObject(raw)
        return ReleaseMetadata(
            artifactID = json.getString("artifact_id"),
            packageName = json.getString("package_name"),
            versionCode = json.getLong("version_code"),
            versionName = json.getString("version_name"),
            size = json.getLong("size"),
            sha256 = json.getString("sha256").lowercase(),
            publisher = json.getString("publisher"),
            releaseNotes = json.optString("release_notes"),
            sourceRevision = json.optString("source_revision"),
            buildID = json.optString("build_id"),
        )
    }

    private fun PendingRelease.toMetadata(): ReleaseMetadata = ReleaseMetadata(
        artifactID = artifact.id,
        packageName = artifact.packageName,
        versionCode = artifact.versionCode,
        versionName = artifact.versionName,
        size = requireNotNull(size),
        sha256 = requireNotNull(sha256),
        publisher = publisher.orEmpty(),
        releaseNotes = releaseNotes.orEmpty(),
        sourceRevision = "",
        buildID = "",
    )

    private fun connection(): Connection {
        val preferences = context.getSharedPreferences(MainActivity.PREFERENCES, Context.MODE_PRIVATE)
        return Connection(
            endpoint = requireNotNull(preferences.getString(MainActivity.KEY_ENDPOINT, null)),
            pin = requireNotNull(preferences.getString(MainActivity.KEY_CERTIFICATE_PIN, null)),
            credential = requireNotNull(CredentialStore(context).load()),
        )
    }

    private fun checkNativeResponse(value: String) {
        check(!value.startsWith("MIGI_ERROR:")) { value.removePrefix("MIGI_ERROR:") }
    }

    private fun statusReceiver(artifactID: String, sessionID: Int): PendingIntent {
        val callback = Intent(context, InstallResultReceiver::class.java).apply {
            action = "$ACTION_INSTALL_RESULT.$sessionID"
            setPackage(context.packageName)
            putExtra(EXTRA_ARTIFACT_ID, artifactID)
            putExtra(EXTRA_EXPECTED_SESSION_ID, sessionID)
        }
        return PendingIntent.getBroadcast(
            context,
            sessionID,
            callback,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    private data class Connection(val endpoint: String, val pin: String, val credential: String)

    companion object {
        private const val MAX_APK_BYTES = 256L shl 20
        private val ARTIFACT_ID = Regex("[A-Za-z0-9_-]{32}")
        private val DOWNLOADABLE_STATES = setOf(
            ReleaseRepository.STATE_PENDING,
            ReleaseRepository.STATE_DISMISSED,
            ReleaseRepository.STATE_FAILED,
        )
        private val downloadLock = Any()

        @Volatile
        internal var activeDownload: NativeReleaseDownload? = null
            private set

        const val ACTION_INSTALL_RESULT = "dev.migi.app.action.INSTALL_RESULT"
        const val EXTRA_ARTIFACT_ID = "artifact_id"
        const val EXTRA_EXPECTED_SESSION_ID = "expected_session_id"

        @Volatile
        var foregroundActivity: Activity? = null
    }
}

internal class NativeReleaseDownload(val artifactID: String) {
    var size: Long = 0

    @Volatile
    var percent: Int = 0
        private set

    @Volatile
    private var cancelled = false

    fun cancel() {
        cancelled = true
    }

    fun isCancelled(): Boolean = cancelled

    fun onTransfer(bytes: Long): Boolean {
        val progress = (bytes * 100 / size).toInt().coerceIn(0, 100)
        if (progress != percent) {
            percent = progress
            ReleaseChanges.publish()
        }
        return cancelled
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val artifactID = intent.getStringExtra(ReleaseInstaller.EXTRA_ARTIFACT_ID) ?: return
        val expectedSession = intent.getIntExtra(ReleaseInstaller.EXTRA_EXPECTED_SESSION_ID, -1)
        val actualSession = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        ReleaseRepository(context).use { repository ->
            val release = repository.findRelease(artifactID) ?: return
            if (
                expectedSession < 0 ||
                actualSession != expectedSession ||
                release.sessionID != expectedSession
            ) {
                return
            }
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    val confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                    val activity = ReleaseInstaller.foregroundActivity
                    if (confirmation != null && activity != null) {
                        activity.startActivity(confirmation)
                    } else {
                        repository.updateState(
                            artifactID,
                            ReleaseRepository.STATE_FAILED,
                            tempPath = release.tempPath,
                            sessionID = expectedSession,
                            error = "Open Migi and tap Install again to confirm",
                        )
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> {
                    release.tempPath?.let { File(it).delete() }
                    repository.updateState(artifactID, ReleaseRepository.STATE_INSTALLED)
                }
                else -> repository.updateState(
                    artifactID,
                    ReleaseRepository.STATE_FAILED,
                    tempPath = release.tempPath,
                    sessionID = expectedSession,
                    error = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                        ?: "Android rejected installation",
                )
            }
        }
    }
}

private fun File.sha256(checkCancellation: () -> Unit): String = FileInputStream(this).use { input ->
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    while (true) {
        checkCancellation()
        val read = input.read(buffer)
        if (read < 0) break
        digest.update(buffer, 0, read)
    }
    digest.digest().joinToString("") { "%02x".format(it) }
}
