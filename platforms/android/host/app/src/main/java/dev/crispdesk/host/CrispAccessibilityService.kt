package dev.crispdesk.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlin.math.hypot

/**
 * Rootless remote touch, live continuous drag, smooth scroll, navigation, and UTF-8 text injection.
 */
class CrispAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CrispAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        private const val SEG_INTERVAL_MS = 28L
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    // Live continuous stroke state (API 26+ willContinue / continueStroke)
    private var pointerDown = false
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var strokeInFlight = false
    private var strokePosX = 0f
    private var strokePosY = 0f
    private var targetPosX = 0f
    private var targetPosY = 0f
    private var pendingUp = false
    private var lastScrollTimeMs = 0L

    private val pumpRunnable = object : Runnable {
        override fun run() {
            pumpStroke()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        HostState.notifyChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No-op: gesture & focus queries are performed on demand.
    }

    override fun onInterrupt() {
        resetGestureState()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        HostState.notifyChanged()
        super.onDestroy()
    }

    private fun screenDimensions(): Pair<Float, Float> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width().toFloat() to bounds.height().toFloat()
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            dm.widthPixels.toFloat() to dm.heightPixels.toFloat()
        }
    }

    fun handleTouch(event: CrispProtocol.TouchEvent) {
        mainHandler.post {
            val (w, h) = screenDimensions()
            val px = (event.normX * (w - 1f)).coerceIn(0f, w - 1f)
            val py = (event.normY * (h - 1f)).coerceIn(0f, h - 1f)

            when (event.action) {
                CrispProtocol.TOUCH_DOWN -> {
                    mainHandler.removeCallbacks(pumpRunnable)
                    pointerDown = true
                    pendingUp = false
                    strokePosX = px
                    strokePosY = py
                    targetPosX = px
                    targetPosY = py
                    activeStroke = null
                    strokeInFlight = false
                    startLiveStroke(px, py)
                }

                CrispProtocol.TOUCH_MOVE -> {
                    if (!pointerDown) return@post
                    targetPosX = px
                    targetPosY = py
                    if (!strokeInFlight && activeStroke != null) {
                        pumpStroke()
                    }
                }

                CrispProtocol.TOUCH_UP -> {
                    if (!pointerDown) return@post
                    targetPosX = px
                    targetPosY = py
                    pendingUp = true
                    if (!strokeInFlight) {
                        pumpStroke()
                    }
                }

                CrispProtocol.TOUCH_CANCEL -> {
                    if (pointerDown) {
                        pendingUp = true
                        if (!strokeInFlight) pumpStroke()
                    }
                }
            }
        }
    }

    private fun startLiveStroke(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, SEG_INTERVAL_MS, true)
        activeStroke = stroke
        strokeInFlight = true
        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    strokeInFlight = false
                    if (pointerDown || pendingUp) {
                        pumpStroke()
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    resetGestureState()
                }
            },
            mainHandler
        )
        if (!ok) {
            resetGestureState()
        }
    }

    private fun pumpStroke() {
        if (strokeInFlight) return
        val prev = activeStroke ?: run {
            resetGestureState()
            return
        }

        val dx = targetPosX - strokePosX
        val dy = targetPosY - strokePosY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        val path = Path().apply {
            moveTo(strokePosX, strokePosY)
            if (dist >= 1.0f) {
                lineTo(targetPosX, targetPosY)
            }
        }

        val shouldContinue = pointerDown && !pendingUp
        val dur = if (shouldContinue) SEG_INTERVAL_MS else 18L

        val nextStroke = try {
            prev.continueStroke(path, 0L, dur, shouldContinue)
        } catch (_: Throwable) {
            resetGestureState()
            return
        }

        strokePosX = targetPosX
        strokePosY = targetPosY
        activeStroke = if (shouldContinue) nextStroke else null
        strokeInFlight = true

        val ok = dispatchGesture(
            GestureDescription.Builder().addStroke(nextStroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    strokeInFlight = false
                    if (!shouldContinue) {
                        resetGestureState()
                    } else if (pendingUp || hypot((targetPosX - strokePosX).toDouble(), (targetPosY - strokePosY).toDouble()) >= 1.5) {
                        pumpStroke()
                    } else {
                        // Keep holding finger down smoothly (for long-press & drag pause).
                        mainHandler.removeCallbacks(pumpRunnable)
                        mainHandler.postDelayed(pumpRunnable, 20L)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    resetGestureState()
                }
            },
            mainHandler
        )
        if (!ok) {
            resetGestureState()
        }
    }

    fun handleWheel(event: CrispProtocol.WheelEvent) {
        mainHandler.post {
            if (pointerDown || strokeInFlight) return@post
            val now = SystemClock.uptimeMillis()
            if (now - lastScrollTimeMs < 75L) return@post
            lastScrollTimeMs = now

            val (w, h) = screenDimensions()
            val cx = (event.normX * (w - 1f)).coerceIn(w * 0.1f, w * 0.9f)
            val cy = (event.normY * (h - 1f)).coerceIn(h * 0.18f, h * 0.82f)

            val swipeDist = (h * 0.24f).coerceIn(160f, 520f)
            val endY = if (event.dy > 0f) {
                (cy - swipeDist).coerceAtLeast(h * 0.06f)
            } else {
                (cy + swipeDist).coerceAtMost(h * 0.94f)
            }
            val path = Path().apply {
                moveTo(cx, cy)
                lineTo(cx, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 95L)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    fun handleNav(action: Int) {
        mainHandler.post {
            val global = when (action) {
                CrispProtocol.NAV_BACK -> GLOBAL_ACTION_BACK
                CrispProtocol.NAV_HOME -> GLOBAL_ACTION_HOME
                CrispProtocol.NAV_RECENTS -> GLOBAL_ACTION_RECENTS
                CrispProtocol.NAV_NOTIFICATIONS -> GLOBAL_ACTION_NOTIFICATIONS
                CrispProtocol.NAV_QUICK_SETTINGS -> GLOBAL_ACTION_QUICK_SETTINGS
                CrispProtocol.NAV_POWER_DIALOG -> GLOBAL_ACTION_POWER_DIALOG
                CrispProtocol.NAV_LOCK_SCREEN -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_LOCK_SCREEN else return@post
                }
                CrispProtocol.NAV_SCREENSHOT -> {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) GLOBAL_ACTION_TAKE_SCREENSHOT else return@post
                }
                else -> return@post
            }
            performGlobalAction(global)
        }
    }

    fun handleTextInput(text: String) {
        if (text.isEmpty()) return
        mainHandler.post {
            val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) {
                try {
                    if (text == "\b") {
                        val existing = focused.text?.toString() ?: ""
                        if (existing.isNotEmpty()) {
                            val args = Bundle().apply {
                                putCharSequence(
                                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                    existing.dropLast(1)
                                )
                            }
                            focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                        }
                        return@post
                    }

                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("CrispDesk", text))
                    val pasted = focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    if (!pasted) {
                        val current = focused.text?.toString() ?: ""
                        val combined = if (focused.isShowingHintText) text else current + text
                        val args = Bundle().apply {
                            putCharSequence(
                                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                                combined
                            )
                        }
                        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    focused.recycle()
                }
            }
        }
    }

    private fun resetGestureState() {
        mainHandler.removeCallbacks(pumpRunnable)
        pointerDown = false
        pendingUp = false
        strokeInFlight = false
        activeStroke = null
    }
}
