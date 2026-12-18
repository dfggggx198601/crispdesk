package dev.crispdesk.host

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    companion object {
        private const val REQ_PROJECTION = 2001
        private const val REQ_NOTIF = 2002
    }

    private lateinit var statusBadge: TextView
    private lateinit var macUrlInput: EditText
    private lateinit var a11yStatusText: TextView
    private lateinit var urlText: TextView
    private lateinit var codeText: TextView
    private lateinit var metaText: TextView
    private lateinit var toggleButton: Button
    private lateinit var a11yButton: Button

    private val stateListener: () -> Unit = { refreshUi() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            }
        }

        val root = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0D12"))
            isFillViewport = true
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(42), dp(20), dp(28))
        }
        root.addView(container)

        val title = TextView(this).apply {
            text = "CrispDesk"
            textSize = 24f
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
        }
        container.addView(title)

        val subtitle = TextView(this).apply {
            text = "双向低延迟远控 · 手机控 Mac / 电脑控手机"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(16))
        }
        container.addView(subtitle)

        // Remote Control My Mac Card (Scheme A fast native fullscreen entry)
        val savedMacUrl = getSharedPreferences(RemoteViewerActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(RemoteViewerActivity.PREF_MAC_URL, RemoteViewerActivity.DEFAULT_MAC_URL)
            ?: RemoteViewerActivity.DEFAULT_MAC_URL

        val macCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131C2E"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#2563EB"))
            }

            addView(TextView(this@MainActivity).apply {
                text = "手机控制我的 Mac / 电脑 (全屏低延迟)"
                textSize = 15f
                setTextColor(Color.parseColor("#93C5FD"))
                typeface = Typeface.DEFAULT_BOLD
            })

            addView(TextView(this@MainActivity).apply {
                text = "支持 60/120fps 硬件解码、触控板/直触切换、⌘⌃⌥⇧ 修饰键栏与文件互传"
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
                setPadding(0, dp(4), 0, dp(10))
            })

            macUrlInput = EditText(this@MainActivity).apply {
                setText(savedMacUrl)
                hint = RemoteViewerActivity.DEFAULT_MAC_URL
                textSize = 14f
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#64748B"))
                typeface = Typeface.MONOSPACE
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setSingleLine(true)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundedBg("#0B0F19", 10)
            }
            addView(macUrlInput, lpMarginBottom(12))

            val macBtnRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            val connectAutoBtn = makeButton("全屏连接 Mac", "#3B82F6", "#FFFFFF") {
                openRemoteMac(startLandscape = false)
            }
            val connectLandscapeBtn = makeButton("横屏全屏连接", "#10B981", "#042F2E") {
                openRemoteMac(startLandscape = true)
            }
            macBtnRow.addView(
                connectAutoBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                }
            )
            macBtnRow.addView(
                connectLandscapeBtn,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            )
            addView(macBtnRow)
        }
        container.addView(macCard, lpMarginBottom(18))

        val hostHeader = TextView(this).apply {
            text = "手机被控模式 (让电脑控制本手机)"
            textSize = 13f
            setTextColor(Color.parseColor("#94A3B8"))
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(8))
        }
        container.addView(hostHeader)

        statusBadge = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(14), dp(10), dp(14), dp(10))
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(statusBadge, lpMarginBottom(14))

        // Connection info card
        val infoCard = makeCard().apply {
            addView(sectionLabel("Connection URL (Open on Windows / Mac / Linux)"))
            urlText = TextView(this@MainActivity).apply {
                textSize = 15f
                setTextColor(Color.parseColor("#60A5FA"))
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(6), 0, dp(10))
            }
            addView(urlText)

            addView(sectionLabel("6-Digit Access Code"))
            codeText = TextView(this@MainActivity).apply {
                textSize = 26f
                setTextColor(Color.WHITE)
                typeface = Typeface.MONOSPACE
                setPadding(0, dp(2), 0, dp(8))
            }
            addView(codeText)

            metaText = TextView(this@MainActivity).apply {
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
            }
            addView(metaText)

            val btnRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(12), 0, 0)
            }
            val copyBtn = makeButton("Copy URL", "#1E293B", "#E2E8F0") {
                val url = primaryUrl()
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("CrispDesk URL", url))
                Toast.makeText(this@MainActivity, "Copied: $url", Toast.LENGTH_SHORT).show()
            }
            val rotateBtn = makeButton("New Code", "#1E293B", "#E2E8F0") {
                if (HostState.isStreaming) {
                    Toast.makeText(this@MainActivity, "Stop sharing before rotating code", Toast.LENGTH_SHORT).show()
                } else {
                    HostState.rotateToken()
                }
            }
            btnRow.addView(copyBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            })
            btnRow.addView(rotateBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnRow)
        }
        container.addView(infoCard, lpMarginBottom(14))

        // Accessibility card
        val a11yCard = makeCard().apply {
            addView(sectionLabel("Step 1 · Remote Touch Permission (No Root)"))
            a11yStatusText = TextView(this@MainActivity).apply {
                textSize = 14f
                setPadding(0, dp(6), 0, dp(10))
            }
            addView(a11yStatusText)
            a11yButton = makeButton("Open Accessibility Settings", "#2563EB", "#FFFFFF") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            addView(a11yButton)
        }
        container.addView(a11yCard, lpMarginBottom(14))

        // Start/Stop button
        toggleButton = makeButton("Start Screen Sharing", "#10B981", "#042F2E") {
            if (HostState.isStreaming) {
                val stop = Intent(this, ScreenShareService::class.java).apply {
                    action = ScreenShareService.ACTION_STOP
                }
                startService(stop)
            } else {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION)
            }
        }
        container.addView(toggleButton, lpMarginBottom(10))

        setContentView(root)
        HostState.addListener(stateListener)
        refreshUi()
    }

    override fun onResume() {
        super.onResume()
        val latestMacUrl = getSharedPreferences(RemoteViewerActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(RemoteViewerActivity.PREF_MAC_URL, RemoteViewerActivity.DEFAULT_MAC_URL)
            ?: RemoteViewerActivity.DEFAULT_MAC_URL
        if (::macUrlInput.isInitialized && macUrlInput.text.toString() != latestMacUrl && !macUrlInput.hasFocus()) {
            macUrlInput.setText(latestMacUrl)
        }
        refreshUi()
    }

    private fun openRemoteMac(startLandscape: Boolean) {
        val url = RemoteViewerActivity.normalizeUrl(macUrlInput.text?.toString().orEmpty())
        macUrlInput.setText(url)
        getSharedPreferences(RemoteViewerActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(RemoteViewerActivity.PREF_MAC_URL, url)
            .apply()
        val intent = Intent(this, RemoteViewerActivity::class.java).apply {
            putExtra(RemoteViewerActivity.EXTRA_TARGET_URL, url)
            putExtra(RemoteViewerActivity.EXTRA_START_LANDSCAPE, startLandscape)
        }
        startActivity(intent)
    }

    override fun onDestroy() {
        HostState.removeListener(stateListener)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PROJECTION && resultCode == RESULT_OK && data != null) {
            val svc = Intent(this, ScreenShareService::class.java).apply {
                action = ScreenShareService.ACTION_START
                putExtra(ScreenShareService.EXTRA_RESULT_CODE, resultCode)
                putExtra(ScreenShareService.EXTRA_RESULT_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(svc)
            } else {
                startService(svc)
            }
        }
    }

    private fun primaryUrl(): String {
        val ip = HostState.localIpv4Addresses().firstOrNull() ?: "<phone-ip>"
        return "http://$ip:${HostState.DEFAULT_PORT}/?token=${HostState.token}"
    }

    private fun refreshUi() {
        val streaming = HostState.isStreaming
        val a11yOk = CrispAccessibilityService.isEnabled()

        statusBadge.text = if (streaming) {
            "● LIVE · ${HostState.clientCount} viewer(s) · ${HostState.resolutionLabel}"
        } else {
            val err = HostState.lastError
            if (err != null) "● STOPPED · $err" else "● READY · Tap Start Screen Sharing below"
        }
        statusBadge.setTextColor(if (streaming) Color.parseColor("#34D399") else Color.parseColor("#CBD5E1"))
        statusBadge.background = roundedBg(if (streaming) "#064E3B" else "#1E293B", 12)

        val ips = HostState.localIpv4Addresses()
        urlText.text = if (ips.isEmpty()) {
            "Connect to Wi-Fi / LAN first"
        } else {
            ips.joinToString("\n") { "http://$it:${HostState.DEFAULT_PORT}/?token=${HostState.token}" }
        }
        codeText.text = HostState.token
        metaText.text = "Device: ${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}"

        if (a11yOk) {
            a11yStatusText.text = "✓ Enabled (Touch, drag, scroll, nav & text input active)"
            a11yStatusText.setTextColor(Color.parseColor("#34D399"))
            a11yButton.text = "Accessibility Enabled"
        } else {
            a11yStatusText.text = "⚠ Disabled (View-only until you enable CrispDesk Remote Control)"
            a11yStatusText.setTextColor(Color.parseColor("#FBBF24"))
            a11yButton.text = "Enable Accessibility Service"
        }

        toggleButton.text = if (streaming) "Stop Screen Sharing" else "Step 2 · Start Screen Sharing"
        toggleButton.background = roundedBg(if (streaming) "#EF4444" else "#10B981", 14)
        toggleButton.setTextColor(if (streaming) Color.WHITE else Color.parseColor("#042F2E"))
    }

    private fun makeCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = roundedBg("#131823", 16)
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(Color.parseColor("#94A3B8"))
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun makeButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(fgHex))
            background = roundedBg(bgHex, 12)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setOnClickListener { onClick() }
        }

    private fun roundedBg(hex: String, radiusDp: Int): GradientDrawable = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun lpMarginBottom(marginDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(marginDp)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
