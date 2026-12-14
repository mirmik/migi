package dev.migi.app

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.WindowCompat
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.time.Instant
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var preferences: SharedPreferences
    private lateinit var endpoint: EditText
    private lateinit var certificatePin: EditText
    private lateinit var status: TextView
    private lateinit var settingsStatus: TextView
    private lateinit var pagerMessage: TextView
    private lateinit var releaseList: LinearLayout
    private lateinit var fileList: LinearLayout
    private lateinit var fileUploadStatus: TextView
    private lateinit var playbackSummary: TextView
    private lateinit var playbackTracks: LinearLayout
    private lateinit var savedPlaylistList: LinearLayout
    private lateinit var savedPlaylistStatus: TextView
    private lateinit var playbackStatus: TextView
    private lateinit var playbackCurrent: TextView
    private lateinit var playbackArtist: TextView
    private lateinit var playbackHeroLabel: TextView
    private lateinit var playbackPosition: TextView
    private lateinit var playbackSeek: Slider
    private lateinit var playbackPlayPause: ImageButton
    private lateinit var playbackPrevious: ImageButton
    private lateinit var playbackNext: ImageButton
    private lateinit var playbackShuffle: ImageButton
    private lateinit var playbackRepeat: ImageButton
    private lateinit var playbackRepeatStatus: TextView
    private lateinit var playbackStopButton: ImageButton
    private lateinit var playbackArtwork: PlaylistArtworkView
    private lateinit var miniArtwork: PlaylistArtworkView
    private lateinit var miniPlayer: MaterialCardView
    private lateinit var miniTitle: TextView
    private lateinit var miniArtist: TextView
    private lateinit var miniPlayPause: ImageButton
    private lateinit var connectionDot: View
    private lateinit var bottomNavigation: BottomNavigationView
    private lateinit var screenRoot: LinearLayout
    private lateinit var batteryButton: Button
    private lateinit var musicPlayerPage: LinearLayout
    private lateinit var musicPlaylistsPage: LinearLayout
    private val musicTabButtons = mutableListOf<MaterialButton>()
    private var musicPlaylistsOpen = false
    private var startingTrack = false
    private var trackStartRequest = 0L
    private val playlistOpenGeneration = AtomicLong()
    private var selectedTab = TAB_STATUS
    private var tabPages: List<View> = emptyList()
    private var videoPanel: VideoPanel? = null
    private var savedVideoState: Bundle? = null
    private var videoFullscreen = false
    private var foregroundStarted = false
    private var playbackTrackRows: List<PlaybackTrackRow> = emptyList()
    private var pendingDownload: SharedFile? = null
    private var fileThumbnails: FileThumbnailLoader? = null
    private val fileRefreshGeneration = AtomicLong()
    private val releaseExecutor = Executors.newSingleThreadExecutor()
    private val releaseRefreshGeneration = AtomicLong()
    private val artworkExecutor = Executors.newSingleThreadExecutor()
    private val artworkRefreshGeneration = AtomicLong()
    private val playlistExecutor = Executors.newSingleThreadExecutor()
    private val playlistRefreshGeneration = AtomicLong()
    private var loadedArtworkKey: String? = null
    private var releaseChanges: AutoCloseable? = null
    private var playbackController: MediaController? = null
    private var playbackControllerFuture: ListenableFuture<MediaController>? = null
    private var lastConnectionRunning: Boolean? = null
    private val playbackHandler = Handler(Looper.getMainLooper())
    private val playbackProgress = object : Runnable {
        override fun run() {
            refreshPlaybackControls()
            refreshConnectionStatus()
            playbackHandler.postDelayed(this, 1_000)
        }
    }
    private val playbackListener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            refreshPlaybackControls()
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) refreshPlaybackQueue()
        }
    }
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == KEY_PAGER_MESSAGE) runOnUiThread(::refreshPagerMessage)
        if (key == KEY_FILES_GENERATION) runOnUiThread(::refreshFiles)
        if (key == PlaybackQueueRepository.KEY_QUEUE) runOnUiThread(::refreshPlaybackQueue)
        if (key == KEY_PLAYBACK_HOT_SWAP_EVENT_ID || key == KEY_PLAYBACK_HOT_SWAP_STATE) {
            runOnUiThread(::refreshPlaybackStatus)
        }
        if (key == KEY_CONNECTION_RECOVERY_ERROR) {
            runOnUiThread { refreshConnectionStatus(force = true) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        selectedTab = savedInstanceState?.getInt(STATE_SELECTED_TAB, TAB_STATUS)
            ?: intent.getIntExtra(EXTRA_OPEN_TAB, TAB_STATUS)
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        musicPlaylistsOpen = savedInstanceState?.getBoolean("music-playlists") ?: false
        savedVideoState = savedInstanceState?.getBundle("video-panel")
        buildContentView()
        showMusicPage(musicPlaylistsOpen)
        handlePairingIntent(intent)
        handleSharedFileIntent(intent)
        openRequestedTab(intent)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
        ) {
            if (selectedTab == TAB_VIDEO) {
                if (videoPanel?.handleBack() != true) showTab(TAB_STATUS)
            } else finish()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("video-panel", videoPanel?.saveState() ?: savedVideoState)
        outState.putBoolean("music-playlists", musicPlaylistsOpen)
        outState.putInt(STATE_SELECTED_TAB, selectedTab)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairingIntent(intent)
        handleSharedFileIntent(intent)
        openRequestedTab(intent)
    }

    override fun onStart() {
        super.onStart()
        foregroundStarted = true
        if (selectedTab == TAB_VIDEO) videoPanel?.start()
        ReleaseInstaller.foregroundActivity = this
        preferences.registerOnSharedPreferenceChangeListener(preferenceListener)
        releaseChanges = ReleaseChanges.subscribe(::refreshReleases)
        refreshPagerMessage()
        refreshReleases(reconcile = true)
        refreshFiles()
        refreshPlaybackQueue()
        refreshSavedPlaylists()
        refreshBatteryOptimizationState()
        refreshConnectionStatus(force = true)
        connectPlaybackController()
        playbackHandler.post(playbackProgress)
    }

    override fun onPause() {
        videoPanel?.pause()
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        videoPanel?.onConfigurationChanged()
    }

    override fun onStop() {
        foregroundStarted = false
        videoPanel?.stop()
        releaseChanges?.close()
        releaseChanges = null
        if (ReleaseInstaller.foregroundActivity === this) {
            ReleaseInstaller.foregroundActivity = null
        }
        preferences.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        playbackHandler.removeCallbacks(playbackProgress)
        disconnectPlaybackController()
        super.onStop()
    }

    override fun onDestroy() {
        fileRefreshGeneration.incrementAndGet()
        fileThumbnails?.close()
        videoPanel?.destroy()
        releaseExecutor.shutdownNow()
        artworkRefreshGeneration.incrementAndGet()
        artworkExecutor.shutdownNow()
        playlistRefreshGeneration.incrementAndGet()
        playlistExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun buildContentView() {
        preferences = getSharedPreferences(PREFERENCES, MODE_PRIVATE)
        endpoint = TextInputEditText(this).apply {
            setText(preferences.getString(KEY_ENDPOINT, ""))
            setTextColor(MigiPalette.text)
            setHintTextColor(MigiPalette.muted)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        certificatePin = TextInputEditText(this).apply {
            setText(preferences.getString(KEY_CERTIFICATE_PIN, ""))
            setTextColor(MigiPalette.text)
            setHintTextColor(MigiPalette.muted)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
        }
        status = TextView(this).apply {
            val recoveryError = preferences.getString(KEY_CONNECTION_RECOVERY_ERROR, null)
            text = when {
                recoveryError != null -> getString(
                    R.string.connection_recovery_failed,
                    recoveryError,
                )
                ConnectionService.isRunning -> getString(R.string.service_running)
                CredentialStore(this@MainActivity).load() == null -> getString(R.string.device_not_paired)
                else -> getString(R.string.service_stopped)
            }
            applyMigiText(16f, weight = Typeface.BOLD)
        }
        pagerMessage = TextView(this).apply {
            applyMigiText(22f, weight = Typeface.BOLD)
            setLineSpacing(0f, 1.12f)
            setTextIsSelectable(true)
        }

        val start = primaryActionButton(R.string.start_connection).apply {
            setOnClickListener { startConfiguredConnection() }
        }
        val stop = secondaryActionButton(R.string.stop_connection).apply {
            setOnClickListener {
                stopService(Intent(this@MainActivity, ConnectionService::class.java))
                updateStatus(R.string.service_stopped)
            }
        }
        batteryButton = secondaryActionButton(R.string.allow_reliable_background_delivery).apply {
            setOnClickListener {
                requestBatteryOptimizationExemption()
            }
        }
        val dndOverride = SwitchMaterial(this).apply {
            text = getString(R.string.play_sounds_during_dnd)
            applyMigiText(15f)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(MigiPalette.primary, MigiPalette.muted),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x806F88E8.toInt(), MigiPalette.outline),
            )
            isChecked = preferences.getBoolean(KEY_DND_OVERRIDE, false)
            setOnCheckedChangeListener { _, enabled ->
                preferences.edit().putBoolean(KEY_DND_OVERRIDE, enabled).apply()
            }
        }
        val hotSwapPlaylists = SwitchMaterial(this).apply {
            text = getString(R.string.playback_hot_swap)
            applyMigiText(15f)
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(MigiPalette.primary, MigiPalette.muted),
            )
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(0x806F88E8.toInt(), MigiPalette.outline),
            )
            isChecked = preferences.getBoolean(KEY_PLAYBACK_HOT_SWAP, false)
            setOnCheckedChangeListener { _, enabled ->
                preferences.edit().putBoolean(KEY_PLAYBACK_HOT_SWAP, enabled).apply()
                if (enabled) {
                    PlaybackQueueRepository(this@MainActivity).current()?.let { queue ->
                        PlaybackService.replaceWhenReady(this@MainActivity, queue.eventID)
                    }
                } else {
                    PlaybackService.cancelPendingReplacement(this@MainActivity)
                }
            }
        }
        val audioVolumeLabel = TextView(this).apply {
            applyMigiText(14f, MigiPalette.muted)
        }
        val audioVolume = SeekBar(this).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(MigiPalette.primary)
            thumbTintList = ColorStateList.valueOf(MigiPalette.primary)
            progress = preferences.getInt(KEY_AUDIO_VOLUME, DEFAULT_AUDIO_VOLUME)
                .coerceIn(0, 100)
            audioVolumeLabel.text = getString(R.string.migi_volume, progress)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    audioVolumeLabel.text = getString(R.string.migi_volume, value)
                    if (fromUser) {
                        preferences.edit().putInt(KEY_AUDIO_VOLUME, value).apply()
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        val padding = (20 * resources.displayMetrics.density).toInt()
        val statusPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(24), padding, dp(36))
            addView(screenHeader(R.string.home_title, R.string.home_subtitle), matchWidth())
            addView(MaterialButton(this@MainActivity).apply {
                text = "Чат с агентом"; isAllCaps = false
                setOnClickListener { startActivity(Intent(this@MainActivity, AgentChatActivity::class.java)) }
            }, matchWidth().apply { topMargin = dp(16) })
            addGap(30)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(color = MigiPalette.surfaceHigh, radiusDp = 22)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(20), dp(18), dp(20), dp(18))
                    connectionDot = View(this@MainActivity).apply {
                        background = roundedDrawable(
                            if (ConnectionService.isRunning) MigiPalette.secondary else MigiPalette.muted,
                            dp(6).toFloat(),
                        )
                    }
                    addView(connectionDot, LinearLayout.LayoutParams(dp(11), dp(11)).apply {
                        marginEnd = dp(14)
                    })
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(sectionLabel(R.string.home_connection_label), matchWidth())
                        addGap(5)
                        addView(status, matchWidth())
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(ImageView(this@MainActivity).apply {
                        setImageResource(R.drawable.ic_eye_small)
                        imageTintList = ColorStateList.valueOf(MigiPalette.primary)
                        setPadding(dp(10), dp(10), dp(10), dp(10))
                        background = roundedDrawable(MigiPalette.surfaceBright, dp(22).toFloat())
                    }, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(12) })
                }, matchWidth())
            }, matchWidth())
            addGap(16)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(color = MigiPalette.surface, radiusDp = 26)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(22), dp(22), dp(22), dp(24))
                    addView(sectionLabel(R.string.home_pager_label), matchWidth())
                    addGap(14)
                    addView(pagerMessage, matchWidth())
                    addView(android.widget.Button(this@MainActivity).apply {
                        text = "Документы"
                        setOnClickListener { startActivity(Intent(this@MainActivity, DocumentsActivity::class.java)) }
                    }, matchWidth())
                }, matchWidth())
            }, matchWidth())
        }
        val playbackPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(24), padding, dp(36))
            addView(screenHeader(R.string.tab_playback, R.string.music_subtitle), matchWidth())
            val musicTabs = LinearLayout(this@MainActivity)
            listOf("Треки", "Плейлисты").forEachIndexed { index, label ->
                val tab = MaterialButton(this@MainActivity).apply {
                    text = label; isAllCaps = false; cornerRadius = dp(18)
                    setPadding(dp(8), 0, dp(8), 0)
                    applyMigiText(14f, weight = Typeface.BOLD)
                    setOnClickListener {
                        showMusicPage(index == 1)
                    }
                }
                musicTabButtons += tab
                musicTabs.addView(tab, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (index > 0) marginStart = dp(6) })
            }
            addGap(16)
            addView(musicTabs, matchWidth())
            addGap(20)
            musicPlayerPage = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(musicPlayerPage, matchWidth())
            musicPlayerPage.apply {
                val hero = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
                val heroText = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                playbackArtwork = PlaylistArtworkView(this@MainActivity).apply {
                    showFallback("migi")
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                    isFocusable = true
                }
                hero.addView(playbackArtwork)
                hero.addView(heroText)
                addView(hero, matchWidth())
                heroText.apply {
                    playbackHeroLabel = sectionLabel(R.string.playlist_ready_label)
                    addView(playbackHeroLabel, matchWidth())
                    addGap(8)
                    playbackCurrent = TextView(this@MainActivity).apply {
                        setText(R.string.playback_nothing_playing)
                        applyMigiText(22f, weight = Typeface.BOLD)
                        maxLines = 2
                    }
                    addView(playbackCurrent, matchWidth())
                    addGap(6)
                    playbackArtist = TextView(this@MainActivity).apply {
                        setText(R.string.playback_unknown_artist)
                        applyMigiText(16f, MigiPalette.muted)
                        maxLines = 1
                    }
                    addView(playbackArtist, matchWidth())
                }
                fun updateArtworkLayout() {
                    val compact = preferences.getBoolean(KEY_COMPACT_ARTWORK, false)
                    hero.orientation = if (compact) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    val size = if (compact) dp(96) else minOf(resources.displayMetrics.widthPixels - dp(40), dp(360))
                    playbackArtwork.layoutParams = LinearLayout.LayoutParams(size, size).apply {
                        gravity = if (compact) Gravity.CENTER_VERTICAL else Gravity.CENTER_HORIZONTAL
                    }
                    playbackArtwork.cornerRadius = dp(if (compact) 20 else 28).toFloat()
                    playbackArtwork.contentDescription = if (compact) "Увеличить обложку" else "Уменьшить обложку"
                    playbackArtwork.tooltipText = playbackArtwork.contentDescription
                    heroText.layoutParams = LinearLayout.LayoutParams(if (compact) 0 else -1, -2).apply {
                        weight = if (compact) 1f else 0f
                        marginStart = if (compact) dp(16) else 0
                        topMargin = if (compact) 0 else dp(24)
                    }
                }
                playbackArtwork.setOnClickListener {
                    preferences.edit().putBoolean(KEY_COMPACT_ARTWORK,
                        !preferences.getBoolean(KEY_COMPACT_ARTWORK, false)).apply()
                    updateArtworkLayout()
                }
                updateArtworkLayout()
                addGap(20)
                playbackSeek = Slider(this@MainActivity).apply {
                    valueFrom = 0f
                    valueTo = PLAYBACK_SEEK_MAX.toFloat()
                    value = 0f
                    isEnabled = false
                    trackActiveTintList = ColorStateList.valueOf(MigiPalette.primary)
                    trackInactiveTintList = ColorStateList.valueOf(MigiPalette.outline)
                    thumbTintList = ColorStateList.valueOf(MigiPalette.primary)
                    haloTintList = ColorStateList.valueOf(0x30829BFF)
                    trackHeight = dp(4)
                    thumbRadius = dp(7)
                    addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
                        override fun onStartTrackingTouch(slider: Slider) = Unit
                        override fun onStopTrackingTouch(slider: Slider) {
                            val controller = playbackController ?: return
                            val duration = controller.duration.takeIf { it > 0 && it != C.TIME_UNSET } ?: return
                            controller.seekTo(duration * slider.value.toLong() / PLAYBACK_SEEK_MAX)
                        }
                    })
                }
                addView(playbackSeek, matchWidth())
                playbackPosition = TextView(this@MainActivity).apply {
                    text = getString(R.string.playback_position, "0:00", "0:00")
                    applyMigiText(12f, MigiPalette.muted)
                    gravity = Gravity.END
                }
                addView(playbackPosition, matchWidth())
                addGap(12)
                val transportControls = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    playbackPrevious = iconButton(
                        R.drawable.ic_previous,
                        getString(R.string.content_previous),
                        sizeDp = 54,
                    ).apply { setOnClickListener { playbackController?.seekToPreviousMediaItem() } }
                    playbackPlayPause = iconButton(
                        R.drawable.ic_play,
                        getString(R.string.content_play_pause),
                        backgroundColor = MigiPalette.primary,
                        tint = MigiPalette.onPrimary,
                        sizeDp = 68,
                    ).apply {
                        setOnClickListener {
                            toggleMusicPlayback()
                        }
                    }
                    playbackNext = iconButton(
                        R.drawable.ic_next,
                        getString(R.string.content_next),
                        sizeDp = 54,
                    ).apply { setOnClickListener { playbackController?.seekToNextMediaItem() } }
                    addView(playbackPrevious, LinearLayout.LayoutParams(dp(54), dp(54)))
                    addView(playbackPlayPause, LinearLayout.LayoutParams(dp(68), dp(68)).apply {
                        marginStart = dp(22)
                        marginEnd = dp(22)
                    })
                    addView(playbackNext, LinearLayout.LayoutParams(dp(54), dp(54)))
                }
                addView(transportControls, matchWidth())
                addGap(14)
                val playbackModes = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    playbackShuffle = iconButton(
                        R.drawable.ic_shuffle,
                        getString(R.string.content_shuffle),
                        sizeDp = 44,
                    ).apply {
                        setOnClickListener {
                            playbackController?.let { it.shuffleModeEnabled = !it.shuffleModeEnabled }
                        }
                    }
                    playbackRepeat = iconButton(
                        R.drawable.ic_repeat,
                        getString(R.string.content_repeat),
                        sizeDp = 44,
                    ).apply {
                        setOnClickListener {
                            playbackController?.let {
                                it.repeatMode = when (it.repeatMode) {
                                    Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                                    Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                                    else -> Player.REPEAT_MODE_OFF
                                }
                            }
                        }
                    }
                    addView(playbackShuffle, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginEnd = dp(16) })
                    addView(playbackRepeat, LinearLayout.LayoutParams(dp(44), dp(44)))
                    playbackStopButton = iconButton(R.drawable.ic_stop, getString(R.string.playback_end_session), sizeDp = 44).apply {
                        setOnClickListener {
                            trackStartRequest++; startingTrack = false
                            playbackController?.stop(); playbackController?.clearMediaItems()
                            PlaybackService.stop(this@MainActivity)
                            refreshPlaybackControls()
                        }
                    }
                    addView(playbackStopButton, LinearLayout.LayoutParams(dp(44), dp(44)).apply { marginStart = dp(16) })
                }
                addView(playbackModes, matchWidth())
                playbackRepeatStatus = TextView(this@MainActivity).apply {
                    applyMigiText(13f, MigiPalette.muted)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                }
                addView(playbackRepeatStatus, matchWidth())
                playbackStatus = TextView(this@MainActivity).apply {
                    applyMigiText(13f, MigiPalette.muted)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(12), 0, 0)
                }
                addView(playbackStatus, matchWidth())
                addGap(20)
                addView(sectionLabel(R.string.queue_title), matchWidth())
                playbackSummary = TextView(this@MainActivity).apply {
                    applyMigiText(14f, MigiPalette.muted)
                    setPadding(0, dp(7), 0, dp(14))
                }
                addView(playbackSummary, matchWidth())
                playbackTracks = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                addView(playbackTracks, matchWidth())
            }
            musicPlaylistsPage = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(sectionLabel(R.string.saved_playlists_title), matchWidth())
                savedPlaylistStatus = TextView(this@MainActivity).apply {
                    applyMigiText(13f, MigiPalette.muted)
                    setPadding(0, dp(7), 0, dp(12))
                }
                addView(savedPlaylistStatus, matchWidth())
                savedPlaylistList = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                }
                addView(savedPlaylistList, matchWidth())
                addView(secondaryActionButton(R.string.saved_playlists_refresh).apply {
                    setOnClickListener { refreshSavedPlaylists() }
                }, matchWidth().apply { topMargin = dp(3) })

            }
            addView(musicPlaylistsPage, matchWidth())
        }
        val filesPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(24), padding, dp(36))
            addView(screenHeader(R.string.tab_files, R.string.files_subtitle), matchWidth())
            addGap(24)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(color = MigiPalette.surfaceHigh, radiusDp = 24)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(20), dp(20), dp(20), dp(20))
                    addView(TextView(this@MainActivity).apply {
                        setText(R.string.files_send_title)
                        applyMigiText(20f, weight = Typeface.BOLD)
                    }, matchWidth())
                    addGap(7)
                    addView(TextView(this@MainActivity).apply {
                        setText(R.string.files_send_body)
                        applyMigiText(14f, MigiPalette.muted)
                        setLineSpacing(0f, 1.15f)
                    }, matchWidth())
                    addGap(18)
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        addView(primaryActionButton(R.string.choose_file, R.drawable.ic_upload).apply {
                            setOnClickListener {
                                startActivityForResult(
                                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                                        addCategory(Intent.CATEGORY_OPENABLE)
                                        type = "*/*"
                                    },
                                    REQUEST_CHOOSE_FILE,
                                )
                            }
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        })
                        addView(secondaryActionButton(R.string.choose_photo, R.drawable.ic_photo).apply {
                            setOnClickListener {
                                startActivityForResult(
                                    Intent(MediaStore.ACTION_PICK_IMAGES).apply {
                                        type = "image/*"
                                        putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit())
                                    },
                                    REQUEST_CHOOSE_PHOTO,
                                )
                            }
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginStart = dp(6)
                        })
                    }, matchWidth())
                    fileUploadStatus = TextView(this@MainActivity).apply {
                        applyMigiText(14f, MigiPalette.muted)
                        setPadding(0, dp(12), 0, 0)
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        visibility = View.GONE
                    }
                    addView(fileUploadStatus, matchWidth())
                }, matchWidth())
            }, matchWidth())
            addGap(26)
            fileList = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            addView(fileList, matchWidth())
        }
        val updatesPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(24), padding, dp(36))
            addView(screenHeader(R.string.tab_updates, R.string.updates_subtitle), matchWidth())
            addGap(24)
            releaseList = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            addView(releaseList, matchWidth())
        }
        val advancedConnectionSettings = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(12), 0, 0)
            addView(inputContainer(R.string.endpoint_hint, endpoint), matchWidth())
            addGap(10)
            addView(inputContainer(R.string.certificate_pin_hint, certificatePin), matchWidth())
        }
        val settingsPage = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, dp(24), padding, dp(36))
            addView(screenHeader(R.string.tab_settings, R.string.settings_subtitle), matchWidth())
            addGap(24)
            addView(sectionLabel(R.string.settings_connection), matchWidth())
            addGap(10)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(radiusDp = 22)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(18), dp(18), dp(18))
                    settingsStatus = TextView(this@MainActivity).apply {
                        text = status.text
                        applyMigiText(16f, weight = Typeface.BOLD)
                    }
                    addView(settingsStatus, matchWidth())
                    addGap(14)
                    addView(secondaryActionButton(R.string.show_advanced_connection_settings).apply {
                        setOnClickListener {
                            val show = advancedConnectionSettings.visibility != View.VISIBLE
                            advancedConnectionSettings.visibility = if (show) View.VISIBLE else View.GONE
                            setText(
                                if (show) R.string.hide_advanced_connection_settings
                                else R.string.show_advanced_connection_settings,
                            )
                        }
                    }, matchWidth())
                    addView(advancedConnectionSettings, matchWidth())
                    addGap(12)
                    addView(start, matchWidth())
                    addView(stop, matchWidth().apply { topMargin = dp(8) })
                    addView(batteryButton, matchWidth().apply { topMargin = dp(8) })
                }, matchWidth())
            }, matchWidth())
            addGap(26)
            addView(sectionLabel(R.string.settings_playback), matchWidth())
            addGap(10)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(radiusDp = 22)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(16), dp(18), dp(18))
                    addView(hotSwapPlaylists, matchWidth())
                    addGap(7)
                    addView(TextView(this@MainActivity).apply {
                        setText(R.string.playback_hot_swap_description)
                        applyMigiText(13f, MigiPalette.muted)
                        setLineSpacing(0f, 1.15f)
                    }, matchWidth())
                }, matchWidth())
            }, matchWidth())
            addGap(26)
            addView(sectionLabel(R.string.settings_sound), matchWidth())
            addGap(10)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(radiusDp = 22)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(18), dp(16), dp(18), dp(16))
                    addView(dndOverride, matchWidth())
                    addGap(14)
                    addView(audioVolumeLabel, matchWidth())
                    addView(audioVolume, matchWidth())
                }, matchWidth())
            }, matchWidth())
            addGap(26)
            addView(sectionLabel(R.string.settings_about), matchWidth())
            if (resources.getBoolean(R.bool.even_g2_available)) {
                addView(secondaryActionButton(R.string.g2_experiment).apply {
                    setOnClickListener {
                        startActivity(Intent(this@MainActivity, G2DisplaySettingsActivity::class.java))
                    }
                }, matchWidth())
            }
            addGap(10)
            addView(MaterialCardView(this@MainActivity).apply {
                applyMigiCard(radiusDp = 22)
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.app_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
                    applyMigiText(15f, MigiPalette.muted)
                    setPadding(dp(18), dp(18), dp(18), dp(18))
                }, matchWidth())
            }, matchWidth())
        }

        tabPages = listOf(statusPage, playbackPage, filesPage, updatesPage, settingsPage).map { page ->
            ScrollView(this).apply {
                isFillViewport = true
                isVerticalScrollBarEnabled = false
                clipToPadding = false
                addView(page, matchWidth())
            }
        }
        tabPages = tabPages + FrameLayout(this)
        val pageHost = FrameLayout(this).apply {
            for (page in tabPages) {
                addView(
                    page,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    ),
                )
            }
        }
        miniPlayer = buildMiniPlayer()
        bottomNavigation = MigiNavigation.create(this, NAV_HOME) { id ->
            MigiNavigation.mainTab(id)?.let(::displayTab)
            true
        }.apply {
            setOnItemReselectedListener { item ->
                MigiNavigation.mainTab(item.itemId)?.let(::displayTab)
            }
        }
        screenRoot = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MigiPalette.background)
            addView(
                pageHost,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
            addView(miniPlayer, matchWidth().apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                bottomMargin = dp(8)
            })
            addView(bottomNavigation, matchWidth())
        }
        screenRoot.applyMigiSystemInsets()
        setContentView(screenRoot)
        showTab(selectedTab)
    }

    private fun showTab(index: Int) {
        displayTab(index)
        if (::bottomNavigation.isInitialized) {
            val navigationID = if (selectedTab == 4) NAV_HOME else NAVIGATION_IDS[selectedTab]
            bottomNavigation.menu.findItem(navigationID)?.isChecked = true
        }
    }

    private fun displayTab(index: Int) {
        val nextTab = index.coerceIn(tabPages.indices)
        if (selectedTab == TAB_VIDEO && nextTab != TAB_VIDEO) videoPanel?.hide()
        selectedTab = nextTab
        if (selectedTab == TAB_VIDEO) {
            if (videoPanel == null) {
                val panel = VideoPanel(this) { fullscreen ->
                    videoFullscreen = fullscreen
                    // The root paints the inset padding around the camera cutout.
                    screenRoot.setBackgroundColor(if (fullscreen) Color.BLACK else MigiPalette.background)
                    bottomNavigation.visibility = if (fullscreen) View.GONE else View.VISIBLE
                    refreshPlaybackControls()
                }
                videoPanel = panel
                (tabPages[TAB_VIDEO] as FrameLayout).addView(panel.create(savedVideoState),
                    FrameLayout.LayoutParams(-1, -1))
                savedVideoState = null
            }
            if (foregroundStarted) videoPanel?.start()
        }
        refreshPlaybackControls()
        tabPages.forEachIndexed { tabIndex, page ->
            page.visibility = if (tabIndex == selectedTab) View.VISIBLE else View.GONE
        }
    }

    private fun openRequestedTab(intent: Intent?) {
        if (tabPages.isEmpty()) return
        if (intent?.hasExtra(EXTRA_OPEN_TAB) == true) {
            showTab(intent.getIntExtra(EXTRA_OPEN_TAB, TAB_STATUS))
            intent.removeExtra(EXTRA_OPEN_TAB)
        }
    }

    private fun screenHeader(title: Int, subtitle: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val titleRow = LinearLayout(this@MainActivity).apply { gravity = Gravity.CENTER_VERTICAL }
        titleRow.addView(TextView(this@MainActivity).apply {
            setText(title)
            applyMigiText(34f, weight = Typeface.BOLD)
            letterSpacing = -0.035f
        }, LinearLayout.LayoutParams(0, -2, 1f))
        if (title == R.string.home_title || title == R.string.tab_settings) {
            titleRow.addView(iconButton(
                if (title == R.string.home_title) R.drawable.ic_nav_settings else R.drawable.ic_back,
                if (title == R.string.home_title) getString(R.string.tab_settings) else "Назад",
                sizeDp = 48,
            ).apply { setOnClickListener { showTab(if (title == R.string.home_title) 4 else TAB_STATUS) } },
                LinearLayout.LayoutParams(dp(48), dp(48)))
        }
        addView(titleRow, matchWidth())
        addGap(7)
        addView(TextView(this@MainActivity).apply {
            setText(subtitle)
            applyMigiText(15f, MigiPalette.muted)
            setLineSpacing(0f, 1.12f)
        }, matchWidth())
    }

    private fun sectionLabel(text: Int): TextView = TextView(this).apply {
        setText(text)
        applyMigiText(11f, MigiPalette.primary, Typeface.BOLD)
        letterSpacing = 0.12f
    }

    private fun primaryActionButton(text: Int, icon: Int = 0): MaterialButton =
        materialActionButton(text, icon, primary = true)

    private fun secondaryActionButton(text: Int, icon: Int = 0): MaterialButton =
        materialActionButton(text, icon, primary = false)

    private fun materialActionButton(text: Int, icon: Int, primary: Boolean): MaterialButton =
        MaterialButton(this).apply {
            setText(text)
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            minimumHeight = dp(52)
            minHeight = dp(52)
            insetTop = 0
            insetBottom = 0
            cornerRadius = dp(16)
            backgroundTintList = ColorStateList.valueOf(
                if (primary) MigiPalette.primary else MigiPalette.surfaceHigh,
            )
            setTextColor(if (primary) MigiPalette.onPrimary else MigiPalette.text)
            strokeWidth = if (primary) 0 else dp(1)
            strokeColor = ColorStateList.valueOf(MigiPalette.outline)
            if (icon != 0) {
                setIconResource(icon)
                iconTint = ColorStateList.valueOf(if (primary) MigiPalette.onPrimary else MigiPalette.primary)
                iconPadding = dp(8)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            }
        }

    private fun iconButton(
        icon: Int,
        description: String,
        backgroundColor: Int = MigiPalette.surfaceHigh,
        tint: Int = MigiPalette.text,
        sizeDp: Int = 48,
    ): ImageButton = ImageButton(this).apply {
        setImageResource(icon)
        imageTintList = ColorStateList.valueOf(tint)
        background = rippleDrawable(this@MainActivity, backgroundColor, sizeDp / 2)
        contentDescription = description
        scaleType = ImageView.ScaleType.CENTER
        setPadding(dp(12), dp(12), dp(12), dp(12))
        minimumWidth = 0
        minimumHeight = 0
    }

    private fun setIconButtonActive(button: ImageButton, active: Boolean) {
        button.background = rippleDrawable(
            this,
            if (active) 0x334F70E2 else MigiPalette.surfaceHigh,
            22,
        )
        button.imageTintList = ColorStateList.valueOf(
            if (active) MigiPalette.primary else MigiPalette.muted,
        )
        button.alpha = if (button.isEnabled) 1f else 0.38f
    }

    private fun inputContainer(hint: Int, input: EditText): TextInputLayout = TextInputLayout(this).apply {
        this.hint = getString(hint)
        boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_OUTLINE
        boxBackgroundColor = MigiPalette.surfaceHigh
        boxStrokeColor = MigiPalette.primary
        defaultHintTextColor = ColorStateList.valueOf(MigiPalette.muted)
        setBoxCornerRadii(
            dp(15).toFloat(),
            dp(15).toFloat(),
            dp(15).toFloat(),
            dp(15).toFloat(),
        )
        addView(input, matchWidth())
    }

    private fun emptyStateCard(title: String, body: String? = null): MaterialCardView =
        MaterialCardView(this).apply {
            applyMigiCard(color = MigiPalette.surface, radiusDp = 20)
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(20))
                addView(TextView(this@MainActivity).apply {
                    text = title
                    applyMigiText(16f, weight = Typeface.BOLD)
                }, matchWidth())
                body?.takeIf { it.isNotBlank() }?.let { message ->
                    addGap(7)
                    addView(TextView(this@MainActivity).apply {
                        text = message
                        applyMigiText(14f, MigiPalette.muted)
                        setLineSpacing(0f, 1.15f)
                    }, matchWidth())
                }
            }, matchWidth())
        }

    private fun buildMiniPlayer(): MaterialCardView = MaterialCardView(this).apply {
        applyMigiCard(color = MigiPalette.surfaceHigh, radiusDp = 20)
        visibility = View.GONE
        isClickable = true
        isFocusable = true
        foreground = rippleDrawable(this@MainActivity, Color.TRANSPARENT, 20)
        contentDescription = getString(R.string.mini_player_description)
        setOnClickListener { showMusicPage(false); showTab(TAB_MUSIC) }
        addView(LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            miniArtwork = PlaylistArtworkView(this@MainActivity).apply {
                cornerRadius = dp(13).toFloat()
                showFallback("migi")
            }
            addView(miniArtwork, LinearLayout.LayoutParams(dp(52), dp(52)))
            addView(LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                miniTitle = TextView(this@MainActivity).apply {
                    applyMigiText(14f, weight = Typeface.BOLD)
                    maxLines = 1
                }
                addView(miniTitle, matchWidth())
                addGap(4)
                miniArtist = TextView(this@MainActivity).apply {
                    applyMigiText(12f, MigiPalette.muted)
                    maxLines = 1
                }
                addView(miniArtist, matchWidth())
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = dp(13)
                marginEnd = dp(8)
            })
            miniPlayPause = iconButton(
                R.drawable.ic_play,
                getString(R.string.content_play_pause),
                backgroundColor = MigiPalette.primary,
                tint = MigiPalette.onPrimary,
                sizeDp = 46,
            ).apply {
                setOnClickListener {
                    playbackController?.let { if (it.isPlaying) it.pause() else it.play() }
                }
            }
            addView(miniPlayPause, LinearLayout.LayoutParams(dp(46), dp(46)))
        }, matchWidth())
    }

    private fun loadPlaylistArtwork(queue: PlaybackQueue) {
        val artwork = queue.artwork
        when (PlaybackArtworkRefreshPolicy.action(loadedArtworkKey, artwork)) {
            PlaybackArtworkRefreshAction.KEEP -> return
            PlaybackArtworkRefreshAction.CLEAR -> {
                loadedArtworkKey = null
                artworkRefreshGeneration.incrementAndGet()
                playbackArtwork.showFallback(queue.name)
                miniArtwork.showFallback((PlaybackService.activeQueueSnapshot() ?: queue).name)
                return
            }
            PlaybackArtworkRefreshAction.LOAD -> Unit
        }
        checkNotNull(artwork)
        val key = PlaybackArtworkRefreshPolicy.key(artwork)
        loadedArtworkKey = key
        val generation = artworkRefreshGeneration.incrementAndGet()
        playbackArtwork.showFallback(queue.name)
        miniArtwork.showFallback((PlaybackService.activeQueueSnapshot() ?: queue).name)
        artworkExecutor.execute {
            val result = runCatching {
                decodeArtwork(PlaybackMediaCache(applicationContext).prepare(artwork))
                    ?: error("Artwork cannot be decoded")
            }
            runOnUiThread {
                if (isDestroyed || generation != artworkRefreshGeneration.get()) return@runOnUiThread
                result.onSuccess { bitmap ->
                    playbackArtwork.showArtwork(queue.name, bitmap)
                    if (PlaybackService.activeQueueSnapshot()?.eventID == queue.eventID) miniArtwork.showArtwork(queue.name, bitmap)
                    else miniArtwork.showFallback((PlaybackService.activeQueueSnapshot() ?: queue).name)
                }.onFailure {
                    loadedArtworkKey = null
                    playbackArtwork.showFallback(queue.name)
                    miniArtwork.showFallback((PlaybackService.activeQueueSnapshot() ?: queue).name)
                }
            }
        }
    }

    private fun refreshPlaybackTrackSelection(activeIndex: Int) {
        for ((index, row) in playbackTrackRows.withIndex()) {
            val active = index == activeIndex
            row.card.setCardBackgroundColor(if (active) 0xFF1E2B48.toInt() else MigiPalette.surface)
            row.card.strokeColor = if (active) MigiPalette.primary else MigiPalette.outline
            row.number.setTextColor(if (active) MigiPalette.primary else MigiPalette.muted)
            row.title.setTextColor(MigiPalette.text)
            row.subtitle.setTextColor(if (active) 0xFFC4CEEC.toInt() else MigiPalette.muted)
        }
    }

    private fun LinearLayout.addGap(heightDp: Int) {
        addView(View(this@MainActivity), LinearLayout.LayoutParams(1, dp(heightDp)))
    }

    private fun connectPlaybackController() {
        if (playbackControllerFuture != null) return
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        val future = MediaController.Builder(this, token).buildAsync()
        playbackControllerFuture = future
        future.addListener({
            if (playbackControllerFuture !== future) {
                return@addListener
            }
            runCatching { future.get() }
                .onSuccess { controller ->
                    playbackController = controller
                    controller.addListener(playbackListener)
                    refreshPlaybackControls()
                    refreshPlaybackQueue()
                }
                .onFailure {
                    playbackControllerFuture = null
                    MediaController.releaseFuture(future)
                    refreshPlaybackControls()
                }
        }, mainExecutor)
    }

    private fun disconnectPlaybackController() {
        playbackController?.removeListener(playbackListener)
        playbackController = null
        playbackControllerFuture?.let(MediaController::releaseFuture)
        playbackControllerFuture = null
    }

    private fun refreshPlaybackControls() {
        if (!::playbackPlayPause.isInitialized) return
        val controller = playbackController
        val sessionHasMedia = controller != null && controller.mediaItemCount > 0
        val queue = PlaybackQueueRepository(this).current()
        val activeQueue = PlaybackService.activeQueueSnapshot()
        val hasMedia = sessionHasMedia && activeQueue?.eventID == queue?.eventID
        val isPlaying = hasMedia && controller?.playWhenReady == true
        playbackPlayPause.isEnabled = (hasMedia || queue != null) && !startingTrack
        playbackPrevious.isEnabled = hasMedia && controller?.hasPreviousMediaItem() == true
        playbackNext.isEnabled = hasMedia && controller?.hasNextMediaItem() == true
        playbackShuffle.isEnabled = hasMedia
        playbackRepeat.isEnabled = hasMedia
        playbackPrevious.alpha = if (playbackPrevious.isEnabled) 1f else 0.32f
        playbackNext.alpha = if (playbackNext.isEnabled) 1f else 0.32f
        playbackPlayPause.alpha = if (playbackPlayPause.isEnabled) 1f else 0.38f
        playbackPlayPause.setImageResource(if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        miniPlayPause.setImageResource(if (controller?.playWhenReady == true) R.drawable.ic_pause else R.drawable.ic_play)
        miniPlayPause.isEnabled = sessionHasMedia
        miniPlayPause.alpha = if (sessionHasMedia) 1f else 0.38f
        setIconButtonActive(playbackShuffle, controller?.shuffleModeEnabled == true)
        val repeatMode = if (hasMedia) controller?.repeatMode ?: Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_OFF
        setIconButtonActive(playbackRepeat, repeatMode != Player.REPEAT_MODE_OFF)
        playbackRepeat.setImageResource(
            if (repeatMode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat,
        )
        playbackShuffle.contentDescription = getString(
            if (controller?.shuffleModeEnabled == true) R.string.playback_shuffle_on else R.string.playback_shuffle_off,
        )
        val repeatDescription = getString(when (repeatMode) {
            Player.REPEAT_MODE_ALL -> R.string.playback_repeat_all
            Player.REPEAT_MODE_ONE -> R.string.playback_repeat_one
            else -> R.string.playback_repeat_off
        })
        playbackRepeat.contentDescription = repeatDescription
        playbackRepeat.tooltipText = repeatDescription
        playbackRepeatStatus.text = repeatDescription
        playbackRepeatStatus.setTextColor(
            if (repeatMode == Player.REPEAT_MODE_OFF) MigiPalette.muted else MigiPalette.primary,
        )
        val sessionMetadata = controller?.currentMediaItem?.mediaMetadata
        val metadata = sessionMetadata.takeIf { hasMedia }
        val title = metadata?.title?.toString()?.takeIf { it.isNotBlank() }
            ?: queue?.name
            ?: getString(R.string.playback_nothing_playing)
        val artist = metadata?.artist?.toString()?.takeIf { it.isNotBlank() }
            ?: queue?.takeIf { !hasMedia }?.let {
                "${it.items.size} треков"
            }
            ?: getString(R.string.playback_unknown_artist)
        playbackCurrent.text = title
        playbackArtist.text = artist
        playbackHeroLabel.setText(if (hasMedia) R.string.now_playing_label else R.string.playlist_ready_label)
        miniTitle.text = sessionMetadata?.title?.toString() ?: title
        miniArtist.text = sessionMetadata?.artist?.toString() ?: activeQueue?.name ?: artist
        miniPlayer.visibility = if (sessionHasMedia && selectedTab != TAB_VIDEO && !videoFullscreen) View.VISIBLE else View.GONE
        playbackStopButton.visibility = if (hasMedia) View.VISIBLE else View.GONE
        val duration = controller?.duration?.takeIf { hasMedia && it > 0 && it != C.TIME_UNSET } ?: 0L
        val position = controller?.currentPosition?.coerceAtLeast(0L)?.coerceAtMost(duration) ?: 0L
        playbackPosition.text = getString(
            R.string.playback_position,
            formatPlaybackTime(position),
            formatPlaybackTime(duration),
        )
        playbackSeek.isEnabled = duration > 0
        if (!playbackSeek.isPressed) {
            playbackSeek.value = if (duration > 0) {
                (position * PLAYBACK_SEEK_MAX / duration).toFloat()
            } else 0f
        }
        refreshPlaybackTrackSelection(
            if (activeQueue?.eventID == queue?.eventID) {
                controller?.currentMediaItemIndex ?: -1
            } else {
                -1
            },
        )
    }

    private fun formatPlaybackTime(milliseconds: Long): String {
        val totalSeconds = milliseconds.coerceAtLeast(0L) / 1_000
        val hours = totalSeconds / 3_600
        val minutes = totalSeconds % 3_600 / 60
        val seconds = totalSeconds % 60
        return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
        else "%d:%02d".format(minutes, seconds)
    }

    private fun refreshPlaybackQueue() {
        if (!::playbackSummary.isInitialized) return
        val queue = PlaybackQueueRepository(this).current()
        playbackTracks.removeAllViews()
        playbackTrackRows = emptyList()
        if (queue == null) {
            playbackSummary.setText(R.string.playback_empty)
            refreshPlaybackStatus(null)
            playbackArtwork.showFallback("migi")
            miniArtwork.showFallback("migi")
            loadedArtworkKey = null
            artworkRefreshGeneration.incrementAndGet()
            refreshPlaybackControls()
            return
        }
        playbackSummary.text = "${queue.name} · ${queue.items.size} треков"
        refreshPlaybackStatus(queue)
        loadPlaylistArtwork(queue)
        val rows = ArrayList<PlaybackTrackRow>(queue.items.size)
        for ((index, track) in queue.items.withIndex()) {
            val number = TextView(this).apply {
                text = getString(R.string.playback_track_number, index + 1)
                applyMigiText(12f, MigiPalette.muted, Typeface.BOLD)
                gravity = Gravity.CENTER
            }
            val title = TextView(this).apply {
                text = track.title
                applyMigiText(15f, weight = Typeface.BOLD)
                maxLines = 1
            }
            val subtitle = TextView(this).apply {
                text = buildString {
                    append(track.artist.ifBlank { getString(R.string.playback_unknown_artist) })
                    append(" · ")
                    append(formatFileSize(track.size))
                }
                applyMigiText(12f, MigiPalette.muted)
                maxLines = 1
            }
            val card = MaterialCardView(this).apply {
                applyMigiCard(radiusDp = 18)
                isClickable = true
                isFocusable = true
                foreground = rippleDrawable(this@MainActivity, Color.TRANSPARENT, 18)
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(13), dp(14), dp(13))
                    addView(number, LinearLayout.LayoutParams(dp(38), dp(38)))
                    addView(LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(title, matchWidth())
                        addGap(4)
                        addView(subtitle, matchWidth())
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginStart = dp(10)
                    })
                }, matchWidth())
                setOnClickListener {
                    if (PlaybackQueueRepository(this@MainActivity).current()?.eventID == queue.eventID) playMusicTrack(index)
                }
            }
            playbackTracks.addView(card, matchWidth().apply { bottomMargin = dp(9) })
            rows += PlaybackTrackRow(card, number, title, subtitle)
        }
        playbackTrackRows = rows
        refreshPlaybackControls()
    }

    private fun refreshSavedPlaylists() {
        if (!::savedPlaylistList.isInitialized || playlistExecutor.isShutdown) return
        val generation = playlistRefreshGeneration.incrementAndGet()
        savedPlaylistStatus.setText(R.string.saved_playlists_loading)
        savedPlaylistList.removeAllViews()
        playlistExecutor.execute {
            val result = runCatching { SavedPlaylistClient(applicationContext).list().filter { it.kind == "audio" } }
            runOnUiThread {
                if (isDestroyed || generation != playlistRefreshGeneration.get()) return@runOnUiThread
                savedPlaylistList.removeAllViews()
                result.onFailure { error ->
                    savedPlaylistStatus.text = getString(
                        R.string.saved_playlists_failed,
                        error.message ?: "unknown error",
                    )
                }.onSuccess { playlists ->
                    if (playlists.isEmpty()) {
                        savedPlaylistStatus.setText(R.string.saved_playlists_empty)
                        return@onSuccess
                    }
                    savedPlaylistStatus.text = resources.getQuantityString(
                        R.plurals.saved_playlists_available,
                        playlists.size,
                        playlists.size,
                    )
                    for (playlist in playlists) {
                        val switchButton = secondaryActionButton(R.string.saved_playlist_open)
                        val card = MaterialCardView(this).apply {
                            applyMigiCard(radiusDp = 18)
                            addView(LinearLayout(this@MainActivity).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                setPadding(dp(17), dp(15), dp(12), dp(15))
                                addView(LinearLayout(this@MainActivity).apply {
                                    orientation = LinearLayout.VERTICAL
                                    addView(TextView(this@MainActivity).apply {
                                        text = playlist.name
                                        applyMigiText(16f, weight = Typeface.BOLD)
                                        maxLines = 2
                                    }, matchWidth())
                                    addGap(5)
                                    addView(TextView(this@MainActivity).apply {
                                        text = resources.getQuantityString(
                                            R.plurals.saved_playlist_tracks,
                                            playlist.trackCount,
                                            playlist.trackCount,
                                        )
                                        applyMigiText(13f, MigiPalette.muted)
                                    }, matchWidth())
                                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                    marginEnd = dp(12)
                                })
                                addView(switchButton, LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ))
                            }, matchWidth())
                        }
                        switchButton.setOnClickListener {
                            openSavedPlaylist(playlist, switchButton)
                        }
                        savedPlaylistList.addView(card, matchWidth().apply { bottomMargin = dp(9) })
                    }
                }
            }
        }
    }

    private fun showMusicPage(playlists: Boolean) {
        musicPlaylistsOpen = playlists
        musicPlayerPage.visibility = if (playlists) View.GONE else View.VISIBLE
        musicPlaylistsPage.visibility = if (playlists) View.VISIBLE else View.GONE
        musicTabButtons.forEachIndexed { index, button ->
            val selected = index == if (playlists) 1 else 0
            button.backgroundTintList = ColorStateList.valueOf(if (selected) MigiPalette.primary else MigiPalette.surfaceHigh)
            button.setTextColor(if (selected) MigiPalette.onPrimary else MigiPalette.muted)
        }
        tabPages.getOrNull(TAB_MUSIC)?.scrollTo(0, 0)
    }

    private fun mediaConnectionIdentity(): List<String?> = listOf(
        DeviceIdentity.get(this), preferences.getString(KEY_ENDPOINT, null),
        preferences.getString(KEY_CERTIFICATE_PIN, null), CredentialStore(this).load(),
    )

    private fun openSavedPlaylist(playlist: SavedPlaylistSummary, button: MaterialButton) {
        if (playlistExecutor.isShutdown) return
        val request = playlistOpenGeneration.incrementAndGet()
        val identity = mediaConnectionIdentity()
        button.isEnabled = false
        savedPlaylistStatus.text = "Открываем ${playlist.name}…"
        playlistExecutor.execute {
            val result = runCatching { SavedPlaylistClient(applicationContext).manifest(playlist.id) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                button.isEnabled = true
                if (request != playlistOpenGeneration.get() || identity != mediaConnectionIdentity()) return@runOnUiThread
                result.mapCatching { PlaybackQueueRepository(this).selectManifest(playlist.id, it) }
                    .onSuccess {
                        refreshPlaybackQueue()
                        showMusicPage(false)
                    }.onFailure { savedPlaylistStatus.text = "Не удалось открыть плейлист: ${it.message}" }
            }
        }
    }

    private fun refreshPlaybackStatus(
        queue: PlaybackQueue? = PlaybackQueueRepository(this).current(),
    ) {
        if (!::playbackStatus.isInitialized) return
        if (queue == null) {
            playbackStatus.text = ""
            return
        }
        val eventID = preferences.getLong(KEY_PLAYBACK_HOT_SWAP_EVENT_ID, -1L)
        val state = preferences.getString(KEY_PLAYBACK_HOT_SWAP_STATE, null)
            ?.takeIf { eventID == queue.eventID }
        val activeEventID = PlaybackService.activeQueueSnapshot()?.eventID
        playbackStatus.setText(when (state) {
            PlaybackService.HOT_SWAP_STATE_PREPARING -> {
                if (activeEventID != null && queue.eventID > activeEventID) {
                    R.string.playback_hot_swap_preparing
                } else {
                    R.string.playback_ready_to_prepare
                }
            }
            PlaybackService.HOT_SWAP_STATE_COMPLETE -> {
                if (
                    activeEventID == queue.eventID &&
                    (playbackController?.mediaItemCount ?: 0) > 0
                ) {
                    R.string.playback_hot_swap_complete
                } else {
                    R.string.playback_ready_to_prepare
                }
            }
            PlaybackService.HOT_SWAP_STATE_FAILED -> {
                if (activeEventID != null && queue.eventID > activeEventID) {
                    R.string.playback_hot_swap_failed
                } else {
                    R.string.playback_ready_to_prepare
                }
            }
            else -> R.string.playback_ready_to_prepare
        })
    }

    private fun toggleMusicPlayback() {
        val controller = playbackController
        val queue = PlaybackQueueRepository(this).current()
        if (controller != null && controller.mediaItemCount > 0 &&
            PlaybackService.activeQueueSnapshot()?.eventID == queue?.eventID) {
            if (controller.playWhenReady) controller.pause() else { controller.prepare(); controller.play() }
        } else playMusicTrack(0)
    }

    private fun playMusicTrack(index: Int) {
        val queue = PlaybackQueueRepository(this).current() ?: return
        if (index !in queue.items.indices) return
        val controller = playbackController
        if (controller != null && PlaybackService.activeQueueSnapshot()?.eventID == queue.eventID && controller.mediaItemCount > index) {
            trackStartRequest++; startingTrack = false
            controller.seekTo(index, 0); controller.prepare(); controller.play()
            return
        }
        val request = ++trackStartRequest
        startingTrack = true
        playbackStatus.setText(R.string.playback_starting)
        refreshPlaybackControls()
        PlaybackService.start(this, queue.eventID, index) { error ->
            if (!isDestroyed && request == trackStartRequest) {
                startingTrack = false
                if (error != null) playbackStatus.text = getString(R.string.playback_failed, error.message ?: "unknown error")
                else refreshPlaybackStatus()
                refreshPlaybackControls()
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 41) { videoPanel?.onActivityResult(requestCode, resultCode, data); return }
        when (requestCode) {
            REQUEST_CHOOSE_FILE,
            REQUEST_CHOOSE_PHOTO -> handleUploadPickerResult(resultCode, data)
            REQUEST_SAVE_FILE -> {
                val file = pendingDownload
                    .also { pendingDownload = null }
                    ?: return
                if (resultCode != RESULT_OK) {
                    updateStatus(R.string.file_selection_cancelled)
                    return
                }
                val destination = data?.data ?: run {
                    updateStatus(R.string.file_share_invalid)
                    return
                }
                updateStatus(R.string.file_downloading)
                thread(name = "migi-file-download") {
                    val result = runCatching { FileExchangeClient(this).download(file, destination) }
                    runOnUiThread {
                        updateStatus(result.fold(
                            onSuccess = { getString(R.string.file_downloaded, file.name) },
                            onFailure = { getString(R.string.file_transfer_failed, it.message ?: "unknown error") },
                        ))
                    }
                }
            }
        }
    }

    private fun handleUploadPickerResult(resultCode: Int, data: Intent?) {
        val uris = sharedFileUris(data)
        when (PickerResultPolicy.classify(resultCode == RESULT_OK, uris.isNotEmpty())) {
            PickerResultPolicy.Outcome.CANCELLED -> {
                updateFileUploadStatus(getString(R.string.file_selection_cancelled))
                return
            }
            PickerResultPolicy.Outcome.MISSING_URI -> {
                updateFileUploadStatus(getString(R.string.file_share_invalid))
                return
            }
            PickerResultPolicy.Outcome.SELECTED -> uploadSharedFiles(uris)
        }
    }

    private fun refreshPagerMessage() {
        pagerMessage.text = preferences.getString(KEY_PAGER_MESSAGE, null)
            ?.takeIf { it.isNotBlank() }
            ?: getString(R.string.pager_empty)
    }

    private fun refreshFiles() {
        val generation = fileRefreshGeneration.incrementAndGet()
        fileThumbnails?.clear()
        fileList.removeAllViews()
        fileList.addView(TextView(this).apply {
            setText(R.string.files_loading)
            applyMigiText(14f, MigiPalette.muted)
        })
        thread(name = "migi-file-list") {
            val result = runCatching { FileExchangeClient(this).list() }
            runOnUiThread {
                if (isDestroyed || generation != fileRefreshGeneration.get()) return@runOnUiThread
                fileList.removeAllViews()
                result.onFailure {
                    fileList.addView(emptyStateCard(getString(R.string.files_failed, it.message ?: "unknown error")))
                }.onSuccess { files ->
                    if (files.isEmpty()) {
                        fileList.addView(emptyStateCard(getString(R.string.files_empty)))
                    }
                    for (file in files) {
                        val image = file.isViewableImage()
                        val pdf = file.isViewablePdf()
                        val glb = file.isViewableGlb()
                        val audio = file.isPlayableAudio()
                        val video = file.isViewableMp4()
                        val canPreview = glb || pdf || image || audio || video || file.isViewableHTML()
                        val thumbnail = if (image) ImageView(this).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            background = roundedDrawable(MigiPalette.surfaceHigh, dp(12).toFloat())
                            setPadding(dp(4), dp(4), dp(4), dp(4))
                            contentDescription = getString(R.string.file_thumbnail, file.name)
                        } else null
                        val content = LinearLayout(this).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(18), dp(17), dp(18), dp(18))
                        }
                        val summary = TextView(this).apply {
                            text = getString(
                                R.string.file_summary,
                                file.name,
                                formatFileSize(file.size),
                                file.source,
                                file.expiresAt.toString(),
                            )
                            applyMigiText(15f, weight = Typeface.BOLD)
                            setLineSpacing(0f, 1.15f)
                            setTextIsSelectable(true)
                            if (image) text = getString(R.string.file_thumbnail_summary, file.name, formatFileSize(file.size))
                        }
                        if (thumbnail != null) {
                            content.addView(LinearLayout(this).apply {
                                orientation = LinearLayout.HORIZONTAL
                                gravity = Gravity.CENTER_VERTICAL
                                addView(thumbnail, LinearLayout.LayoutParams(dp(100), dp(128)).apply { marginEnd = dp(14) })
                                addView(summary, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                            }, matchWidth())
                            val loader = fileThumbnails ?: FileThumbnailLoader(this, fileList).also { fileThumbnails = it }
                            loader.bind(thumbnail, file)
                            content.addGap(10)
                            content.addView(TextView(this).apply {
                                val expiry = java.time.format.DateTimeFormatter.ofLocalizedDateTime(
                                    java.time.format.FormatStyle.SHORT,
                                ).withZone(java.time.ZoneId.systemDefault()).format(file.expiresAt)
                                text = getString(R.string.file_thumbnail_details, file.source, expiry)
                                applyMigiText(12f, MigiPalette.muted)
                            }, matchWidth())
                        } else content.addView(summary)
                        content.addGap(14)
                        val actions = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                        }
                        if (canPreview) {
                            val openLabel = when {
                                glb -> R.string.open_glb_file
                                pdf -> R.string.open_pdf_file
                                image -> R.string.open_image_file
                                audio -> R.string.play_audio_file
                                video -> R.string.play_video_file
                                else -> R.string.open_html_file
                            }
                            val openingLabel = when {
                                glb -> R.string.opening_glb_file
                                pdf -> R.string.opening_pdf_file
                                image -> R.string.opening_image_file
                                audio -> R.string.opening_audio_file
                                video -> R.string.opening_video_file
                                else -> R.string.opening_html_file
                            }
                            actions.addView(secondaryActionButton(openLabel).apply {
                                thumbnail?.setOnClickListener { if (isEnabled) performClick() }
                                setOnClickListener {
                                    val button = this
                                    button.isEnabled = false
                                    button.setText(openingLabel)
                                    updateStatus(openingLabel)
                                    thread(name = "migi-viewer-download") {
                                        val result = runCatching {
                                            val client = FileExchangeClient(this@MainActivity)
                                            when {
                                                glb -> client.downloadGlbForViewing(file)
                                                pdf -> client.downloadPdfForViewing(file)
                                                image -> client.downloadImageForViewing(file)
                                                audio || video -> client.downloadMediaForViewing(file)
                                                else -> client.downloadForViewing(file)
                                            }
                                        }
                                        runOnUiThread {
                                            if (isFinishing || isDestroyed) {
                                                result.getOrNull()?.delete()
                                                return@runOnUiThread
                                            }
                                            button.isEnabled = true
                                            button.setText(openLabel)
                                            result.onSuccess { temporary ->
                                                updateStatus(
                                                    getString(when {
                                                        glb -> R.string.glb_file_opened
                                                        pdf -> R.string.pdf_file_opened
                                                        image -> R.string.image_file_opened
                                                        audio || video -> R.string.video_file_opened
                                                        else -> R.string.html_file_opened
                                                    }, file.name),
                                                )
                                                val context = this@MainActivity
                                                val intent = when {
                                                    glb -> GlbViewerActivity.intent(context, file.name, temporary)
                                                    pdf -> PdfViewerActivity.intent(context, file.name, temporary)
                                                    image -> ImageViewerActivity.intent(context, file.name, temporary)
                                                    audio || video -> SharedMediaViewerActivity.intent(context, file.name, temporary)
                                                    else -> HtmlViewerActivity.intent(context, file.name, temporary)
                                                }
                                                startActivity(intent)
                                            }.onFailure {
                                                val message = getString(
                                                    R.string.file_transfer_failed,
                                                    it.message ?: "unknown error",
                                                )
                                                updateStatus(message)
                                                Toast.makeText(
                                                    this@MainActivity,
                                                    message,
                                                    Toast.LENGTH_LONG,
                                                ).show()
                                            }
                                        }
                                    }
                                }
                            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                                marginEnd = dp(5)
                            })
                        }
                        actions.addView(primaryActionButton(R.string.save_file).apply {
                            setOnClickListener {
                                pendingDownload = file
                                startActivityForResult(
                                    Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                                        addCategory(Intent.CATEGORY_OPENABLE)
                                        type = file.mime
                                        putExtra(Intent.EXTRA_TITLE, file.name)
                                    },
                                    REQUEST_SAVE_FILE,
                                )
                            }
                        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            if (canPreview) marginStart = dp(5)
                        })
                        content.addView(actions, matchWidth())
                        val item = MaterialCardView(this).apply {
                            applyMigiCard(radiusDp = 20)
                            addView(content, matchWidth())
                        }
                        fileList.addView(item, matchWidth().apply { bottomMargin = dp(10) })
                    }
                }
            }
        }
    }

    private fun handleSharedFileIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND && intent?.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = sharedFileUris(intent)
        if (uris.isEmpty()) {
            updateFileUploadStatus(getString(R.string.file_share_invalid))
            return
        }
        setIntent(Intent(this, MainActivity::class.java))
        uploadSharedFiles(uris)
    }

    private fun sharedFileUris(intent: Intent?): List<Uri> {
        val items = buildList {
            intent?.clipData?.let { clips ->
                for (index in 0 until clips.itemCount) add(clips.getItemAt(index).uri)
            }
            when (intent?.action) {
                Intent.ACTION_SEND -> add(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                Intent.ACTION_SEND_MULTIPLE -> addAll(
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) ?: emptyList(),
                )
            }
        }
        return PickerResultPolicy.selectedItems(intent?.data, items)
    }

    private fun uploadSharedFiles(uris: List<Uri>) {
        updateFileUploadStatus(getString(R.string.file_uploading))
        thread(name = "migi-file-upload") {
            val client = FileExchangeClient(applicationContext)
            var uploaded = 0
            var firstError: String? = null
            for ((index, uri) in uris.withIndex()) {
                if (uris.size > 1) runOnUiThread {
                    updateFileUploadStatus(getString(R.string.files_uploading, index + 1, uris.size))
                }
                val result = runCatching { client.upload(uri) }
                if (result.isSuccess) uploaded++
                else if (firstError == null) firstError = result.exceptionOrNull()?.message ?: "unknown error"
                if (uris.size == 1) runOnUiThread {
                    updateFileUploadStatus(result.fold(
                        onSuccess = { getString(R.string.file_uploaded, it.name) },
                        onFailure = { getString(R.string.file_transfer_failed, it.message ?: "unknown error") },
                    ))
                }
            }
            val completed = uploaded
            val error = firstError
            runOnUiThread {
                if (uris.size > 1) updateFileUploadStatus(
                    if (error == null) getString(R.string.files_uploaded, completed)
                    else getString(R.string.files_upload_failed, completed, uris.size, error),
                )
                if (completed > 0) refreshFiles()
            }
        }
    }

    private fun updateFileUploadStatus(message: CharSequence) {
        updateStatus(message)
        fileUploadStatus.text = message
        fileUploadStatus.visibility = View.VISIBLE
    }

    private fun formatFileSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MiB".format(bytes.toDouble() / (1024 * 1024))
        bytes >= 1024 -> "%.1f KiB".format(bytes.toDouble() / 1024)
        else -> "$bytes B"
    }

    private fun refreshReleases(reconcile: Boolean = false) {
        if (releaseExecutor.isShutdown) return
        val generation = releaseRefreshGeneration.incrementAndGet()
        runCatching {
            releaseExecutor.execute {
                val result = runCatching {
                    if (reconcile) ReleaseInstaller(applicationContext).reconcileSessions()
                    ReleaseRepository(applicationContext).use { it.listReleases() }
                }
                runOnUiThread {
                    if (isDestroyed || generation != releaseRefreshGeneration.get()) {
                        return@runOnUiThread
                    }
                    result.onSuccess(::renderReleases).onFailure {
                        updateStatus(getString(
                            R.string.release_failed,
                            it.message ?: it.javaClass.simpleName,
                        ))
                    }
                }
            }
        }
    }

    private fun renderReleases(releases: List<PendingRelease>) {
        releaseList.removeAllViews()
        if (releases.isEmpty()) {
            releaseList.addView(emptyStateCard(
                getString(R.string.releases_empty),
                getString(R.string.updates_empty_body),
            ))
            return
        }
        val activeDownload = ReleaseInstaller.activeDownload
        val installer = ReleaseInstaller(applicationContext)
        for (release in releases) {
            val transfer = activeDownload?.takeIf { it.artifactID == release.artifact.id }
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(18), dp(18), dp(18))
            }
            content.addView(TextView(this).apply {
                text = buildString {
                    append(release.artifact.packageName)
                    append(" ")
                    append(release.artifact.versionName)
                    append(" (")
                    append(release.artifact.versionCode)
                    append(") — ")
                    append(release.state)
                    if (release.state == ReleaseRepository.STATE_DOWNLOADING && transfer != null) {
                        append(" · ")
                        append(getString(R.string.release_download_progress, transfer.percent))
                    }
                    if (release.artifact.packageName == BuildConfig.APPLICATION_ID) {
                        append("\n")
                        append(getString(R.string.self_update_warning))
                    }
                    release.publisher?.takeIf { it.isNotBlank() }?.let {
                        append("\n")
                        append(getString(R.string.release_publisher, it))
                    }
                    release.releaseNotes?.takeIf { it.isNotBlank() }?.let {
                        append("\n")
                        append(getString(R.string.release_notes, it))
                    }
                    release.error?.let { append("\n").append(it) }
                }
                applyMigiText(14f)
                setLineSpacing(0f, 1.18f)
                setTextIsSelectable(true)
            })
            content.addGap(16)
            when {
                release.state == ReleaseRepository.STATE_DOWNLOADING && transfer != null ->
                    content.addView(primaryActionButton(R.string.cancel_release_download).apply {
                        isEnabled = !transfer.isCancelled()
                        setOnClickListener {
                            isEnabled = false
                            installer.cancelDownload(release.artifact.id)
                        }
                    }, matchWidth())
                release.state == ReleaseRepository.STATE_PENDING ||
                    release.state == ReleaseRepository.STATE_DISMISSED ||
                    (release.state == ReleaseRepository.STATE_FAILED && release.tempPath == null) ->
                    content.addView(primaryActionButton(R.string.download_release).apply {
                        isEnabled = activeDownload == null
                        setOnClickListener {
                            isEnabled = false
                            val started = installer.download(release.artifact.id) { result ->
                                runOnUiThread {
                                    if (isDestroyed) return@runOnUiThread
                                    updateStatus(result.fold(
                                        onSuccess = { getString(R.string.release_downloaded) },
                                        onFailure = {
                                            val message = it.message ?: it.javaClass.simpleName
                                            if (it is CancellationException) message
                                            else getString(R.string.release_failed, message)
                                        },
                                    ))
                                }
                            }
                            if (!started) refreshReleases()
                        }
                    }, matchWidth())
                release.tempPath != null && release.state in INSTALLABLE_RELEASE_STATES ->
                    content.addView(primaryActionButton(
                        if (release.artifact.packageName == BuildConfig.APPLICATION_ID) {
                            R.string.install_migi_update
                        } else {
                            R.string.install_release
                        },
                    ).apply {
                        setOnClickListener {
                            if (!packageManager.canRequestPackageInstalls()) {
                                startActivity(installer.unknownSourcesSettingsIntent())
                                updateStatus(R.string.allow_unknown_source)
                                return@setOnClickListener
                            }
                            isEnabled = false
                            installer.install(this@MainActivity, release.artifact.id) { result ->
                                updateStatus(result.fold(
                                    onSuccess = { getString(R.string.install_submitted) },
                                    onFailure = { getString(R.string.release_failed, it.message ?: "unknown error") },
                                ))
                                refreshReleases()
                            }
                        }
                    }, matchWidth())
            }
            val item = MaterialCardView(this).apply {
                applyMigiCard(radiusDp = 20)
                addView(content, matchWidth())
            }
            releaseList.addView(item, matchWidth().apply { bottomMargin = dp(10) })
        }
    }

    private fun refreshBatteryOptimizationState() {
        val exempt = getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(packageName)
        batteryButton.isEnabled = !exempt
        batteryButton.setText(
            if (exempt) R.string.battery_optimization_disabled
            else R.string.allow_reliable_background_delivery,
        )
    }

    private fun requestBatteryOptimizationExemption() {
        if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            refreshBatteryOptimizationState()
            return
        }
        startActivity(
            Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName"),
            ),
        )
    }

    private fun startConfiguredConnection() {
        val value = endpoint.text.toString().trim().trimEnd('/')
        if (!value.startsWith("https://")) {
            endpoint.error = getString(R.string.endpoint_required)
            return
        }
        val pin = normalizePin(certificatePin.text.toString())
        if (pin == null) {
            certificatePin.error = getString(R.string.certificate_pin_required)
            return
        }
        if (CredentialStore(this).load() == null) {
            updateStatus(R.string.device_not_paired)
            return
        }
        getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
            .putString(KEY_ENDPOINT, value)
            .putString(KEY_CERTIFICATE_PIN, pin)
            .apply()
        startForegroundService(
            Intent(this, ConnectionService::class.java).setAction(ConnectionService.ACTION_RECONFIGURE),
        )
        updateStatus(R.string.service_starting)
    }

    private fun handlePairingIntent(intent: Intent?) {
        if (intent?.action != Intent.ACTION_VIEW) return
        val invitation = PairingInvitation.parse(intent.data) ?: run {
            setIntent(Intent(this, MainActivity::class.java))
            updateStatus(R.string.invalid_pairing_invitation)
            return
        }
        // The one-time secret must not be replayed after activity recreation.
        setIntent(Intent(this, MainActivity::class.java))
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_pairing_title)
            .setMessage(
                getString(
                    R.string.confirm_pairing_message,
                    invitation.endpoint,
                    invitation.pin.chunked(2).joinToString(":"),
                    invitation.expiresAt.toString(),
                ),
            )
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.pair_device) { _, _ -> pair(invitation) }
            .show()
    }

    private fun pair(invitation: PairingInvitation) {
        updateStatus(R.string.pairing_in_progress)
        thread(name = "migi-pair") {
            val result = runCatching {
                val response = NativeQuicClient.pair(
                    endpoint = invitation.endpoint,
                    certificatePin = invitation.pin,
                    secret = invitation.secret,
                    deviceID = DeviceIdentity.get(this),
                    deviceName = "${Build.MANUFACTURER} ${Build.MODEL}",
                )
                check(!response.startsWith("MIGI_ERROR:")) {
                    response.removePrefix("MIGI_ERROR:")
                }
                val json = JSONObject(response)
                check(json.getString("device_id") == DeviceIdentity.get(this)) {
                    "Server returned a different device ID"
                }
                CredentialStore(this).save(json.getString("token"))
                check(
                    getSharedPreferences(PREFERENCES, MODE_PRIVATE).edit()
                        .putString(KEY_ENDPOINT, invitation.endpoint)
                        .putString(KEY_CERTIFICATE_PIN, invitation.pin)
                        .commit(),
                ) { "Failed to save paired server" }
                ReleaseInstaller(applicationContext).resetForPairing()
                PlaybackQueueRepository(this).reset()
                VideoLibrary(this).reset()
                PlaybackMediaCache(this).clear()
            }
            runOnUiThread {
                result.onSuccess {
                    endpoint.setText(invitation.endpoint)
                    certificatePin.setText(invitation.pin)
                    refreshFiles()
                    refreshSavedPlaylists()
                    startForegroundService(
                        Intent(this, ConnectionService::class.java)
                            .setAction(ConnectionService.ACTION_RECONFIGURE),
                    )
                    updateStatus(R.string.pairing_complete)
                    requestBatteryOptimizationExemption()
                }.onFailure {
                    updateStatus(getString(R.string.pairing_failed, it.message ?: "unknown error"))
                }
            }
        }
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private fun equalWidth() = LinearLayout.LayoutParams(
        0,
        ViewGroup.LayoutParams.WRAP_CONTENT,
        1f,
    )

    private fun updateStatus(resourceID: Int) {
        updateStatus(getString(resourceID))
    }

    private fun refreshConnectionStatus(force: Boolean = false) {
        val running = ConnectionService.isRunning
        if (!force && lastConnectionRunning == running) return
        lastConnectionRunning = running
        val recoveryError = preferences.getString(KEY_CONNECTION_RECOVERY_ERROR, null)
        updateStatus(
            when {
                recoveryError != null -> getString(
                    R.string.connection_recovery_failed,
                    recoveryError,
                )
                running -> getString(R.string.service_running)
                CredentialStore(this).load() == null -> getString(R.string.device_not_paired)
                else -> getString(R.string.service_stopped)
            },
        )
    }

    private fun updateStatus(message: CharSequence) {
        status.text = message
        if (::settingsStatus.isInitialized) settingsStatus.text = message
        if (::connectionDot.isInitialized) {
            connectionDot.background = roundedDrawable(
                if (ConnectionService.isRunning) MigiPalette.secondary else MigiPalette.muted,
                dp(6).toFloat(),
            )
        }
    }

    private data class PlaybackTrackRow(
        val card: MaterialCardView,
        val number: TextView,
        val title: TextView,
        val subtitle: TextView,
    )

    private data class PairingInvitation(
        val endpoint: String,
        val pin: String,
        val secret: String,
        val expiresAt: Instant,
    ) {
        companion object {
            fun parse(uri: Uri?): PairingInvitation? = runCatching {
                require(uri?.scheme == "migi" && uri.host == "pair")
                val endpoint = requireNotNull(uri.getQueryParameter("endpoint")).trimEnd('/')
                require(endpoint.startsWith("https://"))
                val pin = requireNotNull(normalizePin(uri.getQueryParameter("pin")))
                val secret = requireNotNull(uri.getQueryParameter("secret"))
                require(secret.matches(Regex("^[A-Za-z0-9_-]{43}$")))
                val expires = Instant.parse(requireNotNull(uri.getQueryParameter("expires")))
                require(expires.isAfter(Instant.now()))
                PairingInvitation(endpoint, pin, secret, expires)
            }.getOrNull()
        }
    }

    companion object {
        private val INSTALLABLE_RELEASE_STATES = setOf(
            ReleaseRepository.STATE_DOWNLOADED,
            ReleaseRepository.STATE_INSTALLING,
            ReleaseRepository.STATE_FAILED,
        )
        const val PREFERENCES = "migi"
        const val KEY_ENDPOINT = "endpoint"
        const val KEY_CERTIFICATE_PIN = "certificate_pin"
        const val KEY_PAGER_MESSAGE = "pager_message"
        const val KEY_FILES_GENERATION = "files_generation"
        const val KEY_DND_OVERRIDE = "dnd_override"
        const val KEY_AUDIO_VOLUME = "audio_volume"
        const val KEY_CONNECTION_RECOVERY_ERROR = "connection_recovery_error"
        private const val KEY_COMPACT_ARTWORK = "compact_artwork"
        const val KEY_PLAYBACK_HOT_SWAP = "playback_hot_swap"
        const val KEY_PLAYBACK_HOT_SWAP_EVENT_ID = "playback_hot_swap_event_id"
        const val KEY_PLAYBACK_HOT_SWAP_STATE = "playback_hot_swap_state"
        const val DEFAULT_AUDIO_VOLUME = 100
        const val EXTRA_OPEN_TAB = "dev.migi.app.extra.OPEN_TAB"
        const val TAB_MUSIC = 1
        const val TAB_VIDEO = 5
        private const val REQUEST_CHOOSE_FILE = 20
        private const val REQUEST_SAVE_FILE = 21
        private const val REQUEST_CHOOSE_PHOTO = 22
        private const val STATE_SELECTED_TAB = "selected_tab"
        private const val TAB_STATUS = 0
        private const val PLAYBACK_SEEK_MAX = 1_000
        private const val NAV_HOME = 10_001
        private const val NAV_MUSIC = 10_002
        private const val NAV_FILES = 10_003
        private const val NAV_UPDATES = 10_004
        private const val NAV_SETTINGS = 10_005
        private val NAVIGATION_IDS = intArrayOf(
            NAV_HOME,
            NAV_MUSIC,
            NAV_FILES,
            NAV_UPDATES,
            NAV_SETTINGS,
            MigiNavigation.VIDEO,
        )

        private fun normalizePin(raw: String?): String? {
            if (raw == null) return null
            val trimmed = raw.trim()
            val compact = trimmed.filterNot { it.isWhitespace() || it == ':' }
            return compact.uppercase().takeIf {
                it.length == 64 && it.all { character -> character.isHexDigit() } &&
                    trimmed.all { character -> character.isWhitespace() || character == ':' || character.isHexDigit() }
            }
        }

        private fun Char.isHexDigit(): Boolean = isDigit() || lowercaseChar() in 'a'..'f'
    }
}

internal object PickerResultPolicy {
    // ClipData is authoritative for multi-selection; data can repeat its first URI.
    fun <T> selectedItems(single: T?, multiple: List<T?>): List<T> =
        (multiple + single).filterNotNull().distinct()

    enum class Outcome {
        CANCELLED,
        MISSING_URI,
        SELECTED,
    }

    fun classify(succeeded: Boolean, hasUri: Boolean): Outcome = when {
        !succeeded -> Outcome.CANCELLED
        !hasUri -> Outcome.MISSING_URI
        else -> Outcome.SELECTED
    }
}
