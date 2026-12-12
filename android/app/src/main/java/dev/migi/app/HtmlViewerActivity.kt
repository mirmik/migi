package dev.migi.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import java.io.File
import java.io.IOException

class HtmlViewerActivity : Activity() {
    private var webView: WebView? = null
    private var viewerFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val name = intent.getStringExtra(EXTRA_NAME).orEmpty().take(255)
        val temporary = HtmlViewerPolicy.resolveViewerFile(
            cacheDir,
            intent.getStringExtra(EXTRA_PATH),
        )
        if (temporary == null) {
            showError("Invalid viewer file")
            return
        }
        if (temporary.length() !in 1..HtmlViewerPolicy.MAX_HTML_BYTES) {
            temporary.delete()
            showError("HTML exceeds viewer limit")
            return
        }
        viewerFile = temporary

        val browser = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                javaScriptCanOpenWindowsAutomatically = false
                domStorageEnabled = false
                allowFileAccess = false
                allowContentAccess = false
                blockNetworkLoads = true
                setSupportMultipleWindows(false)
                setSupportZoom(true)
                builtInZoomControls = true
                displayZoomControls = false
                mediaPlaybackRequiresUserGesture = true
            }
            val cookies = CookieManager.getInstance()
            cookies.setAcceptCookie(false)
            cookies.setAcceptThirdPartyCookies(this, false)
            webViewClient = IsolatedViewerClient(temporary)
        }
        webView = browser

        title = name.ifBlank { getString(R.string.files_title) }
        val closeSize = (48 * resources.displayMetrics.density).toInt()
        val closeMargin = (6 * resources.displayMetrics.density).toInt()
        setContentView(FrameLayout(this).apply {
            addView(
                browser,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            addView(ImageButton(this@HtmlViewerActivity).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(MigiPalette.text)
                scaleType = ImageView.ScaleType.CENTER
                minimumWidth = 0
                minimumHeight = 0
                setPadding(dp(13), dp(13), dp(13), dp(13))
                background = rippleDrawable(this@HtmlViewerActivity, 0xDD192231.toInt(), 24)
                elevation = dp(4).toFloat()
                contentDescription = getString(R.string.close_html_viewer)
                setOnClickListener { finish() }
            }, FrameLayout.LayoutParams(closeSize, closeSize, Gravity.TOP or Gravity.END).apply {
                setMargins(closeMargin, closeMargin, closeMargin, closeMargin)
            })
        })
        browser.loadUrl(HtmlViewerPolicy.DOCUMENT_URL)
    }

    override fun onDestroy() {
        webView?.apply {
            stopLoading()
            removeAllViews()
            destroy()
        }
        webView = null
        if (isFinishing) viewerFile?.delete()
        super.onDestroy()
    }

    private fun showError(message: String) {
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MigiPalette.background)
            val padding = (20 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            addView(TextView(this@HtmlViewerActivity).apply {
                text = getString(R.string.html_viewer_failed, message)
                applyMigiText(19f)
            }, matchWidth())
            addView(View(this@HtmlViewerActivity), LinearLayout.LayoutParams(1, dp(18)))
            addView(MaterialButton(this@HtmlViewerActivity).apply {
                setText(R.string.close_html_viewer)
                isAllCaps = false
                backgroundTintList = ColorStateList.valueOf(MigiPalette.primary)
                setTextColor(MigiPalette.onPrimary)
                cornerRadius = dp(16)
                setOnClickListener { finish() }
            }, matchWidth())
        })
    }

    private fun matchWidth() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

    private inner class IsolatedViewerClient(private val file: File) : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true

        override fun shouldInterceptRequest(
            view: WebView?,
            request: WebResourceRequest?,
        ): WebResourceResponse? {
            if (request != null && HtmlViewerPolicy.isDocumentRequest(
                    request.url.toString(), request.method, request.isForMainFrame,
                )
            ) {
                return try {
                    WebResourceResponse(
                        "text/html", Charsets.UTF_8.name(), 200, "OK",
                        mapOf("Cache-Control" to "no-store"), file.inputStream(),
                    )
                } catch (_: IOException) {
                    WebResourceResponse(null, null, 404, "File unavailable", emptyMap(), null)
                }
            }
            if (!HtmlViewerPolicy.blocksSubresource(request?.url?.scheme)) return null
            return WebResourceResponse(null, null, null)
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame && !isFinishing) showError(error.description.toString())
        }

        override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
            if (request.isForMainFrame && !isFinishing) showError(response.reasonPhrase)
        }
    }

    companion object {
        private const val EXTRA_NAME = "name"
        private const val EXTRA_PATH = "path"

        fun intent(context: Context, name: String, file: File): Intent =
            Intent(context, HtmlViewerActivity::class.java)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_PATH, file.absolutePath)
    }
}

internal object HtmlViewerPolicy {
    const val CACHE_DIRECTORY = "html-viewer"
    const val FILE_PREFIX = "view-"
    const val MAX_HTML_BYTES = FileExchangeClient.MAX_FILE_BYTES
    const val DOCUMENT_URL = "https://viewer.invalid/"

    fun isDocumentRequest(url: String, method: String, mainFrame: Boolean): Boolean =
        mainFrame && method == "GET" && url == DOCUMENT_URL

    fun resolveViewerFile(cacheDirectory: File, rawPath: String?): File? {
        if (rawPath.isNullOrBlank()) return null
        return runCatching {
            val root = File(cacheDirectory, CACHE_DIRECTORY).canonicalFile
            val candidate = File(rawPath).canonicalFile
            candidate.takeIf {
                it.isFile &&
                    it.parentFile == root &&
                    it.name.startsWith(FILE_PREFIX) &&
                    it.name.endsWith(".html")
            }
        }.getOrNull()
    }

    fun blocksSubresource(scheme: String?): Boolean =
        scheme?.lowercase() !in setOf("about", "blob", "data")
}
