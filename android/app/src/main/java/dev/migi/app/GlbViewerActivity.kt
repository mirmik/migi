package dev.migi.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.filament.IndirectLight
import com.google.android.filament.Renderer
import com.google.android.filament.Texture
import com.google.android.filament.utils.Manipulator
import com.google.android.filament.utils.ModelViewer
import com.google.android.filament.utils.Utils
import com.google.android.material.button.MaterialButton
import java.io.File
import java.nio.ByteBuffer
import kotlin.concurrent.thread

class GlbViewerActivity : Activity() {
    private var temporary: File? = null
    private var viewer: ModelViewer? = null
    private var resumed = false
    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var hint: TextView

    private val frames = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            val active = viewer ?: return
            if (!resumed) return
            val rendered = active.render(frameTimeNanos)
            if (rendered && active.progress >= 1f && status.isShown) {
                if (active.scene.renderableCount == 0) {
                    status.setText(R.string.glb_viewer_failed)
                    return
                }
                status.visibility = View.GONE
                hint.visibility = View.VISIBLE
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val name = intent.getStringExtra(EXTRA_NAME).orEmpty().take(255)
        title = name
        val file = GlbViewerPolicy.resolveViewerFile(cacheDir, intent.getStringExtra(EXTRA_PATH))
        temporary = file
        surface = SurfaceView(this).apply { contentDescription = name }
        status = TextView(this).apply {
            setText(R.string.glb_viewer_loading)
            applyMigiText(16f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            gravity = Gravity.CENTER
        }
        hint = TextView(this).apply {
            setText(R.string.glb_viewer_hint)
            applyMigiText(13f, MigiPalette.muted)
            visibility = View.INVISIBLE
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MigiPalette.background)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnApplyWindowInsetsListener { view, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                view.setPadding(dp(16) + bars.left, dp(12) + bars.top, dp(16) + bars.right, dp(12) + bars.bottom)
                insets
            }
            addView(LinearLayout(this@GlbViewerActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(TextView(this@GlbViewerActivity).apply {
                    text = name
                    applyMigiText(18f)
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(MaterialButton(this@GlbViewerActivity).apply {
                    setText(R.string.glb_viewer_close)
                    isAllCaps = false
                    setOnClickListener { finish() }
                })
            })
            addView(FrameLayout(this@GlbViewerActivity).apply {
                addView(surface, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(status, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(hint)
        })
        if (file == null) {
            status.setText(R.string.glb_viewer_failed)
            return
        }
        thread(name = "migi-glb-read") {
            val result = runCatching {
                GlbViewerPolicy.mapModel(file).also { GlbViewerPolicy.requireEmbeddedResources(file) }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                result.mapCatching(::showModel).onFailure { error ->
                    Log.w(TAG, "Failed to load GLB", error)
                    status.setText(R.string.glb_viewer_failed)
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility") // Filament uses the surface for orbit and zoom gestures.
    private fun showModel(buffer: ByteBuffer) {
        Utils.init()
        val orbit = Manipulator.Builder()
            .targetPosition(0f, 0f, -4f)
            .orbitHomePosition(2f, 1.5f, 1.5f)
            .viewport(surface.width, surface.height)
            .build(Manipulator.Mode.ORBIT)
        val modelViewer = ModelViewer(surface, manipulator = orbit)
        modelViewer.loadModelGlb(buffer)
        val asset = requireNotNull(modelViewer.asset) { "Invalid GLB model" }
        val bounds = asset.boundingBox
        val extent = bounds.halfExtent.maxOrNull() ?: 0f
        require(asset.renderableEntities.isNotEmpty() && extent in 1e-20f..1e20f &&
            bounds.center.all(Float::isFinite)) { "GLB has no usable geometry" }
        modelViewer.transformToUnitCube()
        modelViewer.camera.setExposure(12f, 1f / 125f, 100f)
        modelViewer.renderer.clearOptions = Renderer.ClearOptions().apply {
            clear = true
            clearColor = doubleArrayOf(0.012, 0.017, 0.026, 1.0)
        }
        addLighting(modelViewer)
        surface.setOnTouchListener(modelViewer)
        viewer = modelViewer
        if (resumed) Choreographer.getInstance().postFrameCallback(frames)
    }

    private fun addLighting(modelViewer: ModelViewer) {
        val engine = modelViewer.engine
        engine.lightManager.apply {
            setDirection(getInstance(modelViewer.light), 0.4f, -0.8f, -0.5f)
        }
        // A neutral reflection keeps metallic materials visible from every angle.
        val reflections = Texture.Builder().width(1).height(1).levels(1)
            .sampler(Texture.Sampler.SAMPLER_CUBEMAP)
            .format(Texture.InternalFormat.RGBA8)
            .build(engine)
        modelViewer.indirectLightCubemap = reflections
        val face = byteArrayOf(96, 96, 96, 127)
        val pixels = ByteBuffer.allocateDirect(6 * face.size)
        repeat(6) { pixels.put(face) }
        pixels.flip()
        reflections.setImage(engine, 0, 0, 0, 0, 1, 1, 6,
            Texture.PixelBufferDescriptor(pixels, Texture.Format.RGBA, Texture.Type.UBYTE))
        modelViewer.scene.indirectLight = IndirectLight.Builder()
            .reflections(reflections)
            .irradiance(1, floatArrayOf(0.6f, 0.6f, 0.6f))
            .intensity(30_000f)
            .build(engine)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        if (viewer != null) Choreographer.getInstance().postFrameCallback(frames)
    }

    override fun onPause() {
        resumed = false
        Choreographer.getInstance().removeFrameCallback(frames)
        super.onPause()
    }

    override fun onDestroy() {
        viewer?.let { active ->
            if (active.engine.isValid) {
                active.scene.indirectLight?.let {
                    active.scene.indirectLight = null
                    active.engine.destroyIndirectLight(it)
                }
            }
        }
        // ModelViewer releases its engine when the surface detaches.
        viewer = null
        if (isFinishing) temporary?.delete()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MigiGlbViewer"
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PATH = "path"
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT

        fun intent(context: Context, name: String, file: File): Intent =
            Intent(context, GlbViewerActivity::class.java)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_PATH, file.absolutePath)
    }
}
