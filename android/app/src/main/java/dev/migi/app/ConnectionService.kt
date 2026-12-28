package dev.migi.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.net.wifi.WifiManager
import java.util.concurrent.atomic.AtomicInteger

class ConnectionService : Service() {
    private var client: EventStreamClient? = null
    private var g2Pager: G2PagerBridge? = null
    private lateinit var eventAudioPlayer: EventAudioPlayer
    private lateinit var connectivityManager: ConnectivityManager
    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var currentNetwork: Network? = null
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (currentNetwork != network) {
                currentNetwork = network
                client?.reconnectNow("Network became available")
            }
        }

        override fun onLost(network: Network) {
            if (currentNetwork == network) {
                currentNetwork = null
                updateConnectionStatus("Network unavailable")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        connectivityManager = getSystemService(ConnectivityManager::class.java)
        eventAudioPlayer = EventAudioPlayer(this)
        connectivityManager.registerDefaultNetworkCallback(networkCallback)
        createChannels()
        getSystemService(NotificationManager::class.java).cancelAll()
        startForeground(
            CONNECTION_NOTIFICATION_ID,
            connectionNotification("Starting QUIC connection"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
        )
        acquireKeepAliveLocks()
        if (resources.getBoolean(R.bool.even_g2_available)) {
            g2Pager = G2PagerBridge(this) { enabled ->
                startForeground(
                    CONNECTION_NOTIFICATION_ID,
                    connectionNotification(if (enabled) "Migi connection • G2 pager enabled" else "Migi connection"),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or
                        (if (enabled) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0),
                )
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_RECONFIGURE) {
            client?.close()
            client = null
        }
        if (client == null) {
            val preferences = getSharedPreferences(MainActivity.PREFERENCES, MODE_PRIVATE)
            val endpoint = preferences.getString(MainActivity.KEY_ENDPOINT, null)
            val certificatePin = preferences.getString(MainActivity.KEY_CERTIFICATE_PIN, null)
            val credential = CredentialStore(this).load()
            if (endpoint.isNullOrBlank() || certificatePin.isNullOrBlank() || credential.isNullOrBlank()) {
                updateConnectionStatus("Pair this device before connecting")
                stopSelf()
                return START_NOT_STICKY
            }

            client = runCatching {
                EventStreamClient(
                    context = this,
                    endpoint = endpoint,
                    certificatePin = certificatePin,
                    credential = credential,
                    onState = ::updateConnectionStatus,
                    onEvent = { it.deliver(::acceptEvent, ::showEvent) },
                ).also { it.start() }
            }.getOrElse {
                updateConnectionStatus("Invalid endpoint: ${it.message}")
                stopSelf()
                return START_NOT_STICKY
            }
            preferences.edit().remove(MainActivity.KEY_CONNECTION_RECOVERY_ERROR).apply()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        g2Pager?.close()
        g2Pager = null
        client?.close()
        client = null
        connectivityManager.unregisterNetworkCallback(networkCallback)
        releaseKeepAliveLocks()
        eventAudioPlayer.close()
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireKeepAliveLocks() {
        runCatching {
            cpuWakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$packageName:connection")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { Log.w(TAG, "Failed to acquire CPU wake lock", it) }

        runCatching {
            @Suppress("DEPRECATION")
            wifiLock = getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$packageName:connection")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
        }.onFailure { Log.w(TAG, "Failed to acquire Wi-Fi lock", it) }
    }

    private fun releaseKeepAliveLocks() {
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
        cpuWakeLock?.let { if (it.isHeld) it.release() }
        cpuWakeLock = null
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(
                CONNECTION_CHANNEL,
                "Migi connection",
                NotificationManager.IMPORTANCE_LOW,
            ).apply { description = "Persistent connection status" },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                EVENT_CHANNEL,
                "Agent events",
                NotificationManager.IMPORTANCE_HIGH,
            ).apply {
                description = "Agent completion and attention alerts with Migi audio cues"
                setSound(null, null)
            },
        )
        for (cue in EventAudioPlayer.Cue.entries) {
            manager.deleteNotificationChannel(cue.legacyBypassChannelID)
        }
    }

    private fun connectionNotification(text: String): Notification =
        Notification.Builder(this, CONNECTION_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Migi")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(mainActivityIntent())
            .build()

    private fun updateConnectionStatus(text: String) {
        Log.i(TAG, text)
        getSystemService(NotificationManager::class.java).notify(
            CONNECTION_NOTIFICATION_ID,
            connectionNotification(text),
        )
    }

    private fun acceptEvent(event: AgentEvent): Boolean = when (event.kind) {
        DocumentRepository.EVENT_KIND -> try {
            DocumentRepository(this).accept(event)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Rejected invalid document ${event.id}", e)
            false
        } catch (e: org.json.JSONException) {
            Log.w(TAG, "Rejected malformed document ${event.id}", e)
            false
        }
        PlaybackQueueCodec.VIDEO_EVENT_KIND -> VideoLibrary(this).accept(event)
        PlaybackQueueCodec.EVENT_KIND -> when (PlaybackQueueRepository(this).accept(event)) {
            PlaybackQueueRepository.Acceptance.NOT_TARGETED,
            PlaybackQueueRepository.Acceptance.DUPLICATE -> false
            PlaybackQueueRepository.Acceptance.INVALID -> {
                Log.w(TAG, "Rejected invalid playback queue event ${event.id} from ${event.agent}")
                false
            }
            PlaybackQueueRepository.Acceptance.STORED -> {
                PlaybackService.replaceWhenReady(this, event.id)
                true
            }
        }
        PAGER_EVENT_KIND -> {
            PagerRepository(this).accept(event)
            event.body.isNotBlank()
        }
        else -> true
    }

    private fun showEvent(event: AgentEvent) {
        if (event.kind == DocumentRepository.EVENT_KIND) {
            val intent = Intent(this, DocumentsActivity::class.java).putExtra(DocumentsActivity.EXTRA_EVENT_ID, event.id)
            val pending = android.app.PendingIntent.getActivity(this, 3000, intent,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, EVENT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_agenda).setContentTitle(event.title)
                .setContentText("Документ от ${event.agent}").setAutoCancel(true).setContentIntent(pending).build()
            getSystemService(NotificationManager::class.java).notify(3000, notification)
            return
        }
        if (event.kind == PlaybackQueueCodec.VIDEO_EVENT_KIND) {
            val intent = Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_OPEN_TAB, MainActivity.TAB_VIDEO)
            val pending = PendingIntent.getActivity(this, 4000, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notification = Notification.Builder(this, EVENT_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play).setContentTitle("Видео готово")
                .setContentText(event.title).setAutoCancel(true).setContentIntent(pending).build()
            getSystemService(NotificationManager::class.java).notify(4000, notification)
            return
        }
        if (event.kind == PlaybackQueueCodec.EVENT_KIND) {
            showPlaybackQueue()
            return
        }
        eventAudioPlayer.play(event)
        val notification = Notification.Builder(this, EVENT_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(event.title)
            .setContentText(event.body.ifBlank { event.agent })
            .setStyle(Notification.BigTextStyle().bigText(event.body))
            .setAutoCancel(true)
            .setContentIntent(if (event.kind == AgentReport.EVENT_KIND) reportIntent(event.id) else mainActivityIntent())
            .build()
        getSystemService(NotificationManager::class.java).notify(
            EVENT_NOTIFICATION_BASE +
                Math.floorMod(nextEventNotification.incrementAndGet(), MAX_ACTIVE_EVENT_NOTIFICATIONS),
            notification,
        )
    }

	private fun showPlaybackQueue() {
		val queue = PlaybackQueueRepository(this).current() ?: return
		val notification = Notification.Builder(this, EVENT_CHANNEL)
			.setSmallIcon(android.R.drawable.ic_media_play)
			.setContentTitle(getString(R.string.playback_queue_ready, queue.name))
			.setContentText(resources.getQuantityString(
				R.plurals.playback_queue_summary,
				queue.items.size,
				queue.items.size,
				queue.agent,
			))
			.setAutoCancel(true)
			.setContentIntent(mainActivityIntent(MainActivity.TAB_MUSIC))
			.build()
		getSystemService(NotificationManager::class.java).notify(
			EVENT_NOTIFICATION_BASE +
				Math.floorMod(nextEventNotification.incrementAndGet(), MAX_ACTIVE_EVENT_NOTIFICATIONS),
			notification,
		)
	}

    private fun reportIntent(eventID: Long): PendingIntent = PendingIntent.getActivity(
        this, 0,
        Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            // Extras alone do not distinguish PendingIntents for two notifications.
            identifier = "report-$eventID"
            putExtra(MainActivity.EXTRA_REPORT_ID, eventID)
        },
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun mainActivityIntent(tab: Int? = null): PendingIntent = PendingIntent.getActivity(
        this,
		tab ?: 0,
		Intent(this, MainActivity::class.java).apply {
			if (tab != null) putExtra(MainActivity.EXTRA_OPEN_TAB, tab)
		},
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val CONNECTION_CHANNEL = "connection"
        // Channel sound behavior is immutable after creation, so changing from
        // the old system sound to app-rendered cues requires a new channel ID.
        private const val EVENT_CHANNEL = "agent-events-v2"
        private const val CONNECTION_NOTIFICATION_ID = 1
        private const val EVENT_NOTIFICATION_BASE = 1000
        private const val MAX_ACTIVE_EVENT_NOTIFICATIONS = 16
		private const val PAGER_EVENT_KIND = "pager.message"
        private const val TAG = "MigiConnection"
        private val nextEventNotification = AtomicInteger(1000)
        const val ACTION_RECONFIGURE = "dev.migi.app.action.RECONFIGURE"

        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
