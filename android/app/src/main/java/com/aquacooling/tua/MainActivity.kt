package com.aquacooling.tua

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {
    private lateinit var connectPanel: View
    private lateinit var browserPanel: View
    private lateinit var webContainer: FrameLayout
    private lateinit var progress: ProgressBar
    private lateinit var status: android.widget.TextView
    private lateinit var foundList: LinearLayout
    private lateinit var address: TextInputEditText
    private lateinit var connectButton: MaterialButton

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }
    private val found = linkedMapOf<String, MaterialButton>()
    private var origin: String? = null
    private var webView: WebView? = null
    private var search: WorkshopSearch? = null
    private var pendingCamera: PermissionRequest? = null
    private var alive = true
    private var manual = false

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val request = pendingCamera
        pendingCamera = null
        if (request == null) return@registerForActivityResult
        if (granted) grantCamera(request)
        else {
            request.deny()
            Toast.makeText(this, R.string.camera_blocked, Toast.LENGTH_LONG).show()
        }
    }

    private val nearbyPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        if (alive) search?.startNsd()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        connectPanel = findViewById(R.id.connect_panel)
        browserPanel = findViewById(R.id.browser_panel)
        webContainer = findViewById(R.id.web_container)
        progress = findViewById(R.id.progress)
        status = findViewById(R.id.status)
        foundList = findViewById(R.id.found_list)
        address = findViewById(R.id.address)
        connectButton = findViewById(R.id.connect)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        connectButton.setOnClickListener { checkTypedAddress() }
        findViewById<View>(R.id.search).setOnClickListener {
            foundList.removeAllViews()
            found.clear()
            startSearch()
        }
        address.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                checkTypedAddress()
                true
            } else {
                false
            }
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() = onBack()
            },
        )

        val saved = prefs.getString(KEY_ORIGIN, null)
        if (savedInstanceState?.getBoolean(KEY_BROWSING) == true && saved != null) {
            origin = saved
            if (ensureWeb() == null) {
                showConnect(getString(R.string.webview_missing))
                address.setText(saved)
                return
            }
            showBrowser()
            val restored = webView?.restoreState(savedInstanceState)
            if (restored == null || restored.size == 0) {
                webView?.loadUrl("$saved/")
            }
        } else if (saved != null) {
            reconnect(saved)
        } else {
            startSearch()
        }
    }

    override fun onPause() {
        super.onPause()
        webView?.onPause()
    }

    override fun onResume() {
        super.onResume()
        webView?.onResume()
    }

    override fun onDestroy() {
        alive = false
        search?.stop()
        pendingCamera?.let { request ->
            try {
                request.deny()
            } catch (_: Exception) {
                // The page already gave up on the camera.
            }
        }
        pendingCamera = null
        webView?.let { web ->
            webContainer.removeView(web)
            web.destroy()
        }
        webView = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView?.saveState(outState)
        outState.putBoolean(KEY_BROWSING, browserPanel.visibility == View.VISIBLE)
    }

    private fun reconnect(saved: String) {
        manual = true
        status.setText(R.string.checking_saved)
        address.setText(saved)
        Thread {
            val identity = Identity.fetch(saved, 2000, 2000)
            runOnUiThread {
                if (!alive) return@runOnUiThread
                manual = false
                if (identity != null) openOrigin(identity.origin)
                else {
                    status.setText(R.string.unreachable)
                    startSearch()
                }
            }
        }.start()
    }

    private fun checkTypedAddress() {
        val imm = getSystemService(InputMethodManager::class.java)
        imm.hideSoftInputFromWindow(address.windowToken, 0)
        val normalized = Origins.normalize(address.text?.toString().orEmpty())
        if (normalized == null) {
            status.setText(R.string.bad_address)
            return
        }
        manual = true
        status.setText(R.string.checking)
        connectButton.isEnabled = false
        Thread {
            val identity = Identity.fetch(normalized, 2500, 2500)
            runOnUiThread {
                if (!alive) return@runOnUiThread
                connectButton.isEnabled = true
                manual = false
                if (identity == null) status.setText(R.string.not_tua)
                else openOrigin(identity.origin)
            }
        }.start()
    }

    private fun openOrigin(raw: String) {
        val normalized = Origins.normalize(raw) ?: run {
            status.setText(R.string.bad_address)
            return
        }
        if (ensureWeb() == null) {
            status.setText(R.string.webview_missing)
            return
        }
        origin = normalized
        prefs.edit().putString(KEY_ORIGIN, normalized).commit()
        search?.stop()
        showBrowser()
        webView?.loadUrl("$normalized/")
    }

    private fun startSearch() {
        search?.stop()
        if (!manual) status.setText(R.string.searching)
        val next = WorkshopSearch(
            this,
            onHost = ::addFound,
            onStatus = ::onSearchStatus,
            onSubnetFinished = {
                val stillLooking = status.text == getString(R.string.searching)
                if (alive && !manual && found.isEmpty() && stillLooking) {
                    status.setText(R.string.none_found)
                }
            },
        )
        search = next
        val needsNearby = Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES) !=
            PackageManager.PERMISSION_GRANTED
        if (needsNearby) {
            next.startSubnet()
            nearbyPermission.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            next.start()
        }
    }

    private fun addFound(pi: FoundPi) {
        if (!alive || found.containsKey(pi.origin)) return
        val button = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
        button.text = getString(R.string.found_pi, pi.name, Origins.shortLabel(pi.origin))
        button.isAllCaps = false
        button.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        button.minHeight = (48 * resources.displayMetrics.density).toInt()
        button.setOnClickListener { openOrigin(pi.origin) }
        val params = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        )
        params.bottomMargin = (8 * resources.displayMetrics.density).toInt()
        foundList.addView(button, params)
        found[pi.origin] = button
        if (!manual) status.setText(R.string.tap_one)
    }

    private fun onSearchStatus(message: Int) {
        if (!alive || manual || found.isNotEmpty()) return
        status.setText(message)
    }

    private fun showBrowser() {
        connectPanel.visibility = View.GONE
        browserPanel.visibility = View.VISIBLE
    }

    private fun showConnect(message: String?) {
        browserPanel.visibility = View.GONE
        connectPanel.visibility = View.VISIBLE
        if (message != null) status.text = message
    }

    private fun onBack() {
        val web = webView
        if (browserPanel.visibility == View.VISIBLE && web != null && web.canGoBack()) {
            web.goBack()
            return
        }
        if (browserPanel.visibility == View.VISIBLE) {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.leave_title)
                .setMessage(R.string.leave_message)
                .setNegativeButton(R.string.stay, null)
                .setPositiveButton(R.string.choose_another) { _, _ ->
                    showConnect(null)
                    origin?.let { address.setText(it) }
                    foundList.removeAllViews()
                    found.clear()
                    startSearch()
                }
                .show()
            return
        }
        finish()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWeb(): WebView? {
        webView?.let { return it }
        val web = try {
            WebView(this)
        } catch (_: Throwable) {
            return null
        }
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.SAFE_BROWSING_ENABLE)) {
            WebSettingsCompat.setSafeBrowsingEnabled(web.settings, false)
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                val target = request.url
                val scheme = target.scheme?.lowercase()
                if (scheme != "http" && scheme != "https") {
                    openOutside(target)
                    return true
                }
                if (!sameServer(target)) {
                    openOutside(target)
                    return true
                }
                return false
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError,
            ) {
                if (!request.isForMainFrame || !unreachable(error)) return
                if (!alive) return
                val saved = origin
                showConnect(getString(R.string.unreachable))
                if (saved != null) address.setText(saved)
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                // The Pi signs its own certificate so the label camera is allowed.
                // Accept that only for the workbench the phone already recognised.
                val target = error.url?.let(Uri::parse)
                if (target != null && sameServer(target)) handler.proceed() else handler.cancel()
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                progress.visibility = View.GONE
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                progress.progress = newProgress
                progress.visibility = if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val target = request.origin
                val wantsCamera = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                if (!sameServer(target) || !wantsCamera) {
                    request.deny()
                    return
                }
                val granted = ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.CAMERA,
                ) == PackageManager.PERMISSION_GRANTED
                if (granted) {
                    grantCamera(request)
                    return
                }
                pendingCamera?.deny()
                pendingCamera = request
                cameraPermission.launch(Manifest.permission.CAMERA)
            }

            override fun onPermissionRequestCanceled(request: PermissionRequest) {
                if (pendingCamera === request) pendingCamera = null
            }
        }
        webContainer.addView(
            web,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        webView = web
        return web
    }

    private fun grantCamera(request: PermissionRequest) {
        val resources = request.resources.filter { it == PermissionRequest.RESOURCE_VIDEO_CAPTURE }
        if (resources.isEmpty()) {
            request.deny()
            return
        }
        request.grant(resources.toTypedArray())
    }

    private fun sameServer(target: Uri): Boolean {
        val base = origin?.let(Uri::parse) ?: return false
        if (!target.host.equals(base.host, ignoreCase = true)) return false
        return portOf(target) == portOf(base)
    }

    private fun portOf(uri: Uri): Int {
        if (uri.port != -1) return uri.port
        return if (uri.scheme.equals("https", ignoreCase = true)) 443 else 80
    }

    private fun openOutside(target: Uri) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, target))
        } catch (_: Exception) {
            Toast.makeText(this, R.string.no_browser, Toast.LENGTH_SHORT).show()
        }
    }

    private fun unreachable(error: WebResourceError): Boolean {
        val code = error.errorCode
        if (
            code == WebViewClient.ERROR_HOST_LOOKUP ||
            code == WebViewClient.ERROR_CONNECT ||
            code == WebViewClient.ERROR_TIMEOUT
        ) {
            return true
        }
        val description = error.description?.toString().orEmpty()
        return description.contains("ERR_INTERNET_DISCONNECTED") ||
            description.contains("ERR_ADDRESS_UNREACHABLE") ||
            description.contains("ERR_CONNECTION_REFUSED") ||
            description.contains("ERR_NAME_NOT_RESOLVED") ||
            description.contains("ERR_CONNECTION_TIMED_OUT")
    }

    companion object {
        private const val PREFS = "tua"
        private const val KEY_ORIGIN = "origin"
        private const val KEY_BROWSING = "browsing"
    }
}
