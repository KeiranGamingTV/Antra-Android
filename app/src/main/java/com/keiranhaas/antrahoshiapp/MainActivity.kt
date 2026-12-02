package com.keiranhaas.antrahoshiapp

import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.view.View
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var swipeRefresh: SwipeRefreshLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var offlineView: View
    private lateinit var saver: FileSaver
    private lateinit var bridge: BlobBridge

    private var hadError = false
    private var failedUrl: String? = null
    private var pendingAction: (() -> Unit)? = null

    private val storagePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingAction
        pendingAction = null
        if (granted) action?.invoke() else toast(getString(R.string.storage_denied))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        root = findViewById(R.id.root)
        webView = findViewById(R.id.webView)
        swipeRefresh = findViewById(R.id.swipeRefresh)
        progressBar = findViewById(R.id.progressBar)
        offlineView = findViewById(R.id.offlineView)

        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsetsCompat.CONSUMED
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        applyBarColor(DEFAULT_BAR_COLOR)

        saver = FileSaver(this)
        bridge = BlobBridge(saver) { toast(it) }

        setupWebView()

        swipeRefresh.setColorSchemeColors(ContextCompat.getColor(this, R.color.antra_blue))
        swipeRefresh.setOnChildScrollUpCallback { _, _ -> webView.scrollY > 0 }
        swipeRefresh.setOnRefreshListener { webView.reload() }

        findViewById<Button>(R.id.retryButton).setOnClickListener {
            hadError = false
            offlineView.visibility = View.GONE
            webView.loadUrl(failedUrl ?: HOME_URL)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack() && offlineView.visibility != View.VISIBLE) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        val restored = savedInstanceState != null && webView.restoreState(savedInstanceState) != null
        if (!restored) {
            webView.loadUrl(intent?.data?.toString() ?: HOME_URL)
        }
    }

    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }
        webView.setBackgroundColor(DEFAULT_BAR_COLOR)
        webView.addJavascriptInterface(bridge, "AntraBridge")

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url.scheme.orEmpty()
                if (scheme in INTERNAL_SCHEMES) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: ActivityNotFoundException) {
                }
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                hadError = false
            }

            override fun onPageFinished(view: WebView, url: String?) {
                swipeRefresh.isRefreshing = false
                if (hadError) return
                offlineView.visibility = View.GONE
                view.evaluateJavascript(
                    "(function(){var m=document.querySelector('meta[name=theme-color]');return m?m.content:'';})()"
                ) { result ->
                    val value = result?.trim('"').orEmpty()
                    if (value.isNotEmpty()) {
                        try {
                            applyBarColor(Color.parseColor(value))
                        } catch (_: IllegalArgumentException) {
                        }
                    }
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) {
                    hadError = true
                    failedUrl = request.url.toString()
                    swipeRefresh.isRefreshing = false
                    progressBar.visibility = View.GONE
                    offlineView.visibility = View.VISIBLE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                progressBar.progress = newProgress
                progressBar.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            val mime = mimeType.orEmpty()
            val name = FileSaver.cleanName(URLUtil.guessFileName(url, contentDisposition, mime))
            withStoragePermission {
                when {
                    url.startsWith("blob:") -> downloadBlob(url, name, mime)
                    url.startsWith("data:") -> downloadDataUrl(url, name)
                    else -> enqueueDownload(url, userAgent, mime, name)
                }
            }
        }
    }

    private fun enqueueDownload(url: String, userAgent: String?, mime: String, name: String) {
        try {
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (mime.isNotEmpty()) setMimeType(mime)
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (!userAgent.isNullOrEmpty()) addRequestHeader("User-Agent", userAgent)
                webView.url?.let { addRequestHeader("Referer", it) }
                setTitle(name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(
                    Environment.DIRECTORY_DOWNLOADS,
                    "${FileSaver.FOLDER}/$name"
                )
            }
            getSystemService(DownloadManager::class.java).enqueue(request)
            toast("Downloading $name")
        } catch (e: Exception) {
            toast("Download failed")
        }
    }

    private fun downloadDataUrl(url: String, name: String) {
        Thread {
            try {
                val saved = saver.saveDataUrl(url, name)
                toast("Saved to Downloads/${FileSaver.FOLDER}: $saved")
            } catch (e: Exception) {
                toast("Download failed")
            }
        }.start()
    }

    private fun downloadBlob(url: String, name: String, mime: String) {
        val js = """
            (async function() {
              const b = AntraBridge;
              let id = '';
              try {
                const blob = await (await fetch(${JSONObject.quote(url)})).blob();
                id = b.begin(${JSONObject.quote(name)}, blob.type || ${JSONObject.quote(mime)});
                if (!id) return;
                const size = 3 * 1024 * 1024;
                for (let o = 0; o < blob.size; o += size) {
                  const buf = new Uint8Array(await blob.slice(o, o + size).arrayBuffer());
                  let bin = '';
                  for (let i = 0; i < buf.length; i += 32768) {
                    bin += String.fromCharCode.apply(null, buf.subarray(i, i + 32768));
                  }
                  b.chunk(id, btoa(bin));
                }
                b.finish(id);
              } catch (e) {
                b.fail(id, String(e));
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
        toast("Downloading $name")
    }

    private fun withStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            action()
        } else {
            pendingAction = action
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun applyBarColor(color: Int) {
        root.setBackgroundColor(color)
        val light = ColorUtils.calculateLuminance(color) > 0.5
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    private fun toast(text: String) {
        runOnUiThread { Toast.makeText(this, text, Toast.LENGTH_SHORT).show() }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.let { webView.loadUrl(it.toString()) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onStart() {
        super.onStart()
        webView.onResume()
    }

    override fun onStop() {
        super.onStop()
        CookieManager.getInstance().flush()
        if (!bridge.isBusy) webView.onPause()
    }

    override fun onDestroy() {
        swipeRefresh.removeView(webView)
        webView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val HOME_URL = "https://antra.hoshi.cfd"
        private val DEFAULT_BAR_COLOR = Color.parseColor("#16151C")
        private val INTERNAL_SCHEMES = setOf("http", "https", "blob", "data", "about", "javascript")
    }
}