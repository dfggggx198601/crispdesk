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
 * Rootless remote touch, swipe/fling, smooth wheel scroll, navigation, and UTF-8 text injection.
 * Uses clean single-shot GestureDescription strokes (willContinue=false) for 100% reliability
 * across OEM ROMs (MagicOS, MIUI, ColorOS, OneUI, Pixel).
 */
class CrispAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: CrispAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var pointerDown = false
    private var downTimeMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var movedDistance = 0f
    private val movePoints = ArrayList<Pair<Float, Float>>(64)
    private var lastScrollTimeMs = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        HostState.notifyChanged()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // On-demand gesture & focus queries only.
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
            val now = SystemClock.uptimeMillis()

            when (event.action) {
                CrispProtocol.TOUCH_DOWN -> {
                    pointerDown = true
                    downTimeMs = now
                    downX = px
                    downY = py
                    lastX = px
                    lastY = py
                    movedDistance = 0f
                    movePoints.clear()
                    movePoints.add(px to py)
                }

                CrispProtocol.TOUCH_MOVE -> {
                    if (!pointerDown) return@post
                    val dist = hypot((px - lastX).toDouble(), (py - lastY).toDouble()).toFloat()
                    if (dist >= 6f) {
                        movedDistance += dist
                        lastX = px
                        lastY = py
                        if (movePoints.size < 48) {
                            movePoints.add(px to py)
                        } else {
                            movePoints[movePoints.lastIndex] = px to py
                        }
                    }
                }

                CrispProtocol.TOUCH_UP -> {
                    if (!pointerDown) return@post
                    val elapsed = (now - downTimeMs).coerceAtLeast(1L)
                    if (movedDistance < 18f) {
                        // Crisp 35ms tap; hold >= 360ms triggers intentional long-press.
                        val dur = if (elapsed >= 360L) elapsed.coerceIn(500L, 900L) else 35L
                        dispatchTap(downX, downY, dur)
                    } else {
                        if (movePoints.lastOrNull() != (px to py)) {
                            movePoints.add(px to py)
                        }
                        // Fast, snappy swipe duration (80..220ms) preserves natural Android fling inertia.
                        val dur = elapsed.coerceIn(80L, 220L)
                        dispatchPolyline(movePoints, dur)
                    }
                    resetGestureState()
                }

                CrispProtocol.TOUCH_CANCEL -> {
                    resetGestureState()
                }
            }
        }
    }

    fun handleWheel(event: CrispProtocol.WheelEvent) {
        mainHandler.post {
            if (pointerDown) return@post
            val now = SystemClock.uptimeMillis()
            if (now - lastScrollTimeMs < 90L) return@post
            lastScrollTimeMs = now

            val (w, h) = screenDimensions()
            val cx = (event.normX * (w - 1f)).coerceIn(w * 0.1f, w * 0.9f)
            val cy = (event.normY * (h - 1f)).coerceIn(h * 0.18f, h * 0.82f)

            val swipeDist = (h * 0.25f).coerceIn(180f, 540f)
            val endY = if (event.dy > 0f) {
                (cy - swipeDist).coerceAtLeast(h * 0.06f)
            } else {
                (cy + swipeDist).coerceAtMost(h * 0.94f)
            }
            val path = Path().apply {
                moveTo(cx, cy)
                lineTo(cx, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 110L)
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

    private fun dispatchTap(x: Float, y: Float, durationMs: Long) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun dispatchPolyline(points: List<Pair<Float, Float>>, durationMs: Long) {
        if (points.size < 2) return
        val path = Path().apply {
            moveTo(points[0].first, points[0].second)
            for (i in 1 until points.size) {
                lineTo(points[i].first, points[i].second)
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    private fun resetGestureState() {
        pointerDown = false
        movedDistance = 0f
        movePoints.clear()
    }
}
