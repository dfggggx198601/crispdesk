package dev.crispdesk.host

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.abs

class RemoteViewerActivity : Activity() {

    companion object {
        const val EXTRA_TARGET_URL = "target_url"
        const val EXTRA_START_LANDSCAPE = "start_landscape"
        const val PREFS_NAME = "crispdesk_viewer_prefs"
        const val PREF_MAC_URL = "mac_url"
        const val PREF_LAN_URL = "mac_lan_url"
        const val PREF_TAILSCALE_URL = "mac_tailscale_url"
        const val PREF_ORIENTATION_MODE = "orientation_mode" // 0 = sensor, 1 = landscape, 2 = portrait
        const val DEFAULT_LAN_URL = "http://192.168.3.51:7444"
        const val DEFAULT_TAILSCALE_URL = "https://applemacbook-pro.tail4b87f.ts.net:7443"
        const val DEFAULT_MAC_URL = DEFAULT_LAN_URL

        private const val REQ_FILE_CHOOSER = 3001

        fun getLanUrl(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return normalizeUrl(prefs.getString(PREF_LAN_URL, DEFAULT_LAN_URL) ?: DEFAULT_LAN_URL)
        }

        fun getTailscaleUrl(ctx: Context): String {
            val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            return normalizeUrl(prefs.getString(PREF_TAILSCALE_URL, DEFAULT_TAILSCALE_URL) ?: DEFAULT_TAILSCALE_URL)
        }

        fun normalizeUrl(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return DEFAULT_MAC_URL
            return if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                "http://$trimmed"
            }
        }
    }

    private lateinit var rootLayout: FrameLayout
    private lateinit var webView: WebView
    private lateinit var loadingBar: ProgressBar
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var fabButton: TextView

    private var currentUrl: String = DEFAULT_MAC_URL
    private var orientationMode: Int = 0 // 0 = sensor, 1 = landscape, 2 = portrait
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var lastBackPressMs: Long = 0L
    private val approvedSslHosts = HashSet<String>()

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        preferHighRefreshRate()

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val incomingUrl = intent?.getStringExtra(EXTRA_TARGET_URL)
        currentUrl = normalizeUrl(incomingUrl ?: prefs.getString(PREF_MAC_URL, DEFAULT_MAC_URL) ?: DEFAULT_MAC_URL)
        prefs.edit().putString(PREF_MAC_URL, currentUrl).apply()

        orientationMode = if (intent?.hasExtra(EXTRA_START_LANDSCAPE) == true) {
            if (intent.getBooleanExtra(EXTRA_START_LANDSCAPE, false)) 1 else prefs.getInt(PREF_ORIENTATION_MODE, 0)
        } else {
            prefs.getInt(PREF_ORIENTATION_MODE, 0)
        }
        applyOrientationMode(orientationMode, save = false)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#09090B"))
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#09090B"))
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            isFocusable = true
            isFocusableInTouchMode = true
        }
        configureWebView(webView)
        rootLayout.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 15
            visibility = View.VISIBLE
        }
        rootLayout.addView(
            loadingBar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3)).apply {
                gravity = Gravity.TOP
            }
        )

        errorBanner = buildErrorBanner()
        rootLayout.addView(
            errorBanner,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        )

        fabButton = buildFloatingMenuPill()
        rootLayout.addView(
            fabButton,
            FrameLayout.LayoutParams(dp(36), dp(36)).apply {
                gravity = Gravity.TOP or Gravity.START
                topMargin = dp(14)
                marginStart = dp(10)
            }
        )

        setContentView(rootLayout)
        setupFullscreenAndImeInsets()

        webView.loadUrl(currentUrl)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        webView.onResume()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        try {
            webView.stopLoading()
            webView.loadUrl("about:blank")
            rootLayout.removeView(webView)
            webView.removeAllViews()
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 1800L) {
            finish()
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "再滑一次返回退出远程控制（或点左上角 ⋮ 菜单）", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE_CHOOSER) {
            val cb = filePathCallback
            filePathCallback = null
            if (cb == null) return
            if (resultCode != RESULT_OK || data == null) {
                cb.onReceiveValue(null)
                return
            }
            val results = mutableListOf<Uri>()
            val clip = data.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { results.add(it) }
                }
            } else {
                data.data?.let { results.add(it) }
            }
            cb.onReceiveValue(if (results.isEmpty()) null else results.toTypedArray())
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(wv: WebView) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            allowFileAccess = true
            allowContentAccess = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            textZoom = 100
        }

        wv.setDownloadListener { url, _, _, _, _ ->
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Throwable) {
                Toast.makeText(this, "无法打开下载链接: $url", Toast.LENGTH_SHORT).show()
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val scheme = request.url?.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                    true
                } catch (_: Throwable) {
                    true
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                loadingBar.visibility = View.GONE
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    loadingBar.visibility = View.GONE
                    showConnectionError(
                        "无法连接 Mac ($currentUrl)\n${error.description}\n请确认手机与 Mac 在同一 Wi-Fi 或已连接 Tailscale。"
                    )
                }
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(
                view: WebView,
                handler: SslErrorHandler,
                error: SslError
            ) {
                val host = try {
                    Uri.parse(error.url ?: currentUrl).host?.lowercase().orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (host.isNotEmpty() && approvedSslHosts.contains(host)) {
                    handler.proceed()
                    return
                }
                if (isPrivateOrTailnetHost(host)) {
                    AlertDialog.Builder(this@RemoteViewerActivity)
                        .setTitle("信任局域网 / Tailscale 证书？")
                        .setMessage("目标主机 $host 使用了自签名 HTTPS 证书，是否继续连接？")
                        .setPositiveButton("信任并连接") { _, _ ->
                            if (host.isNotEmpty()) approvedSslHosts.add(host)
                            handler.proceed()
                        }
                        .setNegativeButton("取消") { _, _ ->
                            handler.cancel()
                            showConnectionError("已取消自签名 HTTPS 连接：$currentUrl")
                        }
                        .setCancelable(false)
                        .show()
                } else {
                    handler.cancel()
                    showConnectionError("SSL 证书校验失败：$currentUrl")
                }
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                if (newProgress in 1..99) {
                    loadingBar.visibility = View.VISIBLE
                    loadingBar.progress = newProgress
                } else {
                    loadingBar.visibility = View.GONE
                }
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    try {
                        request.grant(request.resources)
                    } catch (_: Throwable) {
                    }
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                filePathCallback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams
            ): Boolean {
                this@RemoteViewerActivity.filePathCallback?.onReceiveValue(null)
                this@RemoteViewerActivity.filePathCallback = filePathCallback
                val pickIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    startActivityForResult(
                        Intent.createChooser(pickIntent, "选择要发送到 Mac 的文件"),
                        REQ_FILE_CHOOSER
                    )
                    true
                } catch (_: ActivityNotFoundException) {
                    this@RemoteViewerActivity.filePathCallback = null
                    false
                }
            }
        }
    }

    private fun buildErrorBanner(): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E6131823"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            visibility = View.GONE
        }

        errorText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#F1F5F9"))
            gravity = Gravity.CENTER
        }
        card.addView(errorText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        }

        val retryBtn = makePillButton("重试连接", "#10B981", "#042F2E") {
            errorBanner.visibility = View.GONE
            loadingBar.visibility = View.VISIBLE
            webView.loadUrl(currentUrl)
        }
        val editBtn = makePillButton("修改地址", "#2563EB", "#FFFFFF") {
            showChangeUrlDialog()
        }
        val exitBtn = makePillButton("退出", "#334155", "#F8FAFC") {
            finish()
        }

        btnRow.addView(retryBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) })
        btnRow.addView(editBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) })
        btnRow.addView(exitBtn)

        card.addView(btnRow)
        return card
    }

    private fun showConnectionError(msg: String) {
        errorText.text = msg
        errorBanner.visibility = View.VISIBLE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildFloatingMenuPill(): TextView {
        val pill = TextView(this).apply {
            text = "⋮"
            textSize = 18f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            alpha = 0.42f
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#B318181B"))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.parseColor("#4DFFFFFF"))
            }
        }

        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var downRawX = 0f
        var downRawY = 0f
        var startX = 0f
        var startY = 0f
        var dragging = false

        pill.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.alpha = 0.95f
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    startX = v.x
                    startY = v.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downRawX
                    val dy = ev.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                    }
                    if (dragging) {
                        val maxX = (rootLayout.width - v.width - dp(6)).coerceAtLeast(dp(6)).toFloat()
                        val maxY = (rootLayout.height - v.height - dp(6)).coerceAtLeast(dp(6)).toFloat()
                        v.x = (startX + dx).coerceIn(dp(6).toFloat(), maxX)
                        v.y = (startY + dy).coerceIn(dp(6).toFloat(), maxY)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().alpha(0.42f).setStartDelay(1200L).setDuration(250L).start()
                    if (!dragging && ev.actionMasked == MotionEvent.ACTION_UP) {
                        showQuickMenu()
                    } else if (dragging && rootLayout.width > 0) {
                        val snapX = if (v.x + v.width / 2f < rootLayout.width / 2f) {
                            dp(8).toFloat()
                        } else {
                            (rootLayout.width - v.width - dp(8)).toFloat()
                        }
                        v.animate().x(snapX).setDuration(160L).start()
                    }
                    true
                }
                else -> false
            }
        }
        return pill
    }

    private fun showQuickMenu() {
        val orientLabel = when (orientationMode) {
            1 -> "屏幕方向：当前锁定横屏（点击切为竖屏）"
            2 -> "屏幕方向：当前锁定竖屏（点击切为自动旋转）"
            else -> "屏幕方向：当前自动旋转（点击锁定横屏）"
        }
        val usingTailscale = currentUrl.contains(".ts.net", ignoreCase = true) ||
            currentUrl.startsWith("https://100.", ignoreCase = true) ||
            currentUrl.startsWith("http://100.", ignoreCase = true)
        val switchRouteLabel = if (usingTailscale) {
            "切换到：家里 Wi-Fi 直连 (局域网)"
        } else {
            "切换到：外网 Tailscale 直连"
        }
        val items = arrayOf(
            switchRouteLabel,
            orientLabel,
            "刷新 / 重新连接 Mac",
            "修改当前连接地址",
            "在系统浏览器中打开",
            "退出远程控制"
        )
        AlertDialog.Builder(this)
            .setTitle("CrispDesk · 远程控制 Mac")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val nextUrl = if (usingTailscale) getLanUrl(this) else getTailscaleUrl(this)
                        currentUrl = nextUrl
                        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                            .edit()
                            .putString(PREF_MAC_URL, currentUrl)
                            .apply()
                        errorBanner.visibility = View.GONE
                        loadingBar.visibility = View.VISIBLE
                        webView.loadUrl(currentUrl)
                    }
                    1 -> {
                        val next = when (orientationMode) {
                            0 -> 1
                            1 -> 2
                            else -> 0
                        }
                        applyOrientationMode(next, save = true)
                    }
                    2 -> {
                        errorBanner.visibility = View.GONE
                        loadingBar.visibility = View.VISIBLE
                        webView.reload()
                    }
                    3 -> showChangeUrlDialog()
                    4 -> {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(currentUrl)))
                        } catch (_: Throwable) {
                        }
                    }
                    5 -> finish()
                }
                hideSystemBars()
            }
            .setOnDismissListener { hideSystemBars() }
            .show()
    }

    private fun showChangeUrlDialog() {
        val input = EditText(this).apply {
            setText(currentUrl)
            setSelection(text.length)
            hint = DEFAULT_MAC_URL
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setSingleLine(true)
            setPadding(dp(18), dp(14), dp(18), dp(14))
        }
        AlertDialog.Builder(this)
            .setTitle("Mac 连接地址 (TailRemote / LAN / Tailscale)")
            .setView(input)
            .setPositiveButton("连接") { _, _ ->
                currentUrl = normalizeUrl(input.text?.toString().orEmpty())
                getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(PREF_MAC_URL, currentUrl)
                    .apply()
                errorBanner.visibility = View.GONE
                loadingBar.visibility = View.VISIBLE
                webView.loadUrl(currentUrl)
                hideSystemBars()
            }
            .setNegativeButton("取消") { _, _ -> hideSystemBars() }
            .show()
    }

    private fun applyOrientationMode(mode: Int, save: Boolean) {
        orientationMode = mode
        if (save) {
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putInt(PREF_ORIENTATION_MODE, mode)
                .apply()
        }
        requestedOrientation = when (mode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> ActivityInfo.SCREEN_ORIENTATION_USER
        }
    }

    private fun setupFullscreenAndImeInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
        // Resize rootLayout above the Android IME so TailRemote's modifier #keyBar sits right above the keyboard.
        ViewCompat.setOnApplyWindowInsetsListener(rootLayout) { view, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            view.setPadding(0, 0, 0, imeBottom)
            insets
        }
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun preferHighRefreshRate() {
        try {
            val disp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            } ?: return
            val currentMode = disp.mode
            val bestMode = disp.supportedModes
                .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
                .maxByOrNull { it.refreshRate }
            if (bestMode != null && bestMode.modeId != currentMode.modeId) {
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = bestMode.modeId
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun isPrivateOrTailnetHost(host: String): Boolean {
        if (host.isEmpty()) return false
        if (host == "localhost" || host == "127.0.0.1" || host.endsWith(".local") || host.endsWith(".ts.net")) {
            return true
        }
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt()
            val b = parts[1].toInt()
            if (a == 10) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true // Tailscale CGNAT 100.64.0.0/10
        }
        return false
    }

    private fun makePillButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(fgHex))
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10).toFloat()
            }
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
