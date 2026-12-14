package dev.migi.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.google.android.material.button.MaterialButton
import java.io.File

@OptIn(UnstableApi::class)
class SharedMediaViewerActivity : Activity() {
    private var temporary: File? = null
    private val audioOnly get() = temporary?.name?.endsWith(SharedMediaViewerPolicy.AUDIO_SUFFIX) == true
    private var player: ExoPlayer? = null
    private var positionMs = 0L
    private var playWhenReady = true
    private lateinit var playerView: PlayerView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty().take(255)
        title = name
        temporary = SharedMediaViewerPolicy.resolveViewerFile(cacheDir, intent.getStringExtra(EXTRA_PATH))
        positionMs = savedInstanceState?.getLong(STATE_POSITION) ?: 0L
        playWhenReady = savedInstanceState?.getBoolean(STATE_PLAY_WHEN_READY, true) ?: true

        status = TextView(this).apply {
            applyMigiText(16f)
            setText(if (audioOnly) R.string.audio_viewer_failed else R.string.video_viewer_failed)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MigiPalette.background)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right, dp(12) + bars.bottom)
                insets
            }
            addView(LinearLayout(this@SharedMediaViewerActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@SharedMediaViewerActivity).apply {
                    text = name
                    applyMigiText(18f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(MaterialButton(this@SharedMediaViewerActivity).apply {
                    setText(R.string.close_video_viewer)
                    isAllCaps = false
                    setOnClickListener { finish() }
                })
            })
            addView(status)
        }
        playerView = (layoutInflater.inflate(R.layout.migi_video_player, content, false) as PlayerView).apply {
            if (audioOnly) {
                controllerShowTimeoutMs = 0
                controllerHideOnTouch = false
            }
            setShowBuffering(PlayerView.SHOW_BUFFERING_ALWAYS)
        }
        content.addView(playerView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(content)
    }

    override fun onStart() {
        super.onStart()
        val file = temporary
        if (file == null || !file.isFile) {
            showError()
            return
        }
        status.visibility = View.GONE
        playerView.visibility = View.VISIBLE
        val active = ExoPlayer.Builder(this).build()
        player = active
        playerView.player = active
        active.setAudioAttributes(
            AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(
                if (audioOnly) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE,
            ).build(),
            true,
        )
        active.setHandleAudioBecomingNoisy(true)
        active.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                playerView.keepScreenOn = isPlaying
            }

            override fun onPlayerError(error: PlaybackException) {
                showError()
            }
        })
        val item = MediaItem.Builder().setUri(Uri.fromFile(file)).apply {
            if (!audioOnly) setMimeType(MimeTypes.VIDEO_MP4)
        }.build()
        active.setMediaItem(item, positionMs)
        active.playWhenReady = playWhenReady
        active.prepare()
    }

    private fun showError() {
        playerView.keepScreenOn = false
        playerView.visibility = View.INVISIBLE
        status.visibility = View.VISIBLE
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putLong(STATE_POSITION, player?.currentPosition ?: positionMs)
        outState.putBoolean(STATE_PLAY_WHEN_READY, player?.playWhenReady ?: playWhenReady)
        super.onSaveInstanceState(outState)
    }

    override fun onStop() {
        player?.let { active ->
            positionMs = active.currentPosition
            playWhenReady = active.playWhenReady
            playerView.player = null
            playerView.keepScreenOn = false
            active.release()
        }
        player = null
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) temporary?.delete()
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PATH = "path"
        private const val STATE_POSITION = "position"
        private const val STATE_PLAY_WHEN_READY = "playWhenReady"

        fun intent(context: Context, name: String, file: File): Intent =
            Intent(context, SharedMediaViewerActivity::class.java)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_PATH, file.absolutePath)
    }
}
