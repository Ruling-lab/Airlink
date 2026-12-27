package com.airlink.cast.sender

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.res.Configuration
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import kotlin.math.abs

class RemoteControlAccessibilityService : AccessibilityService() {

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    @Volatile private var cachedW: Float = 1080f
    @Volatile private var cachedH: Float = 2400f

    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastX: Float = 0f
    private var lastY: Float = 0f
    private var downTimeMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        refreshScreenSize()
        instance = this
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        refreshScreenSize()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun refreshScreenSize() {
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            cachedW = metrics.widthPixels.toFloat().coerceAtLeast(320f)
            cachedH = metrics.heightPixels.toFloat().coerceAtLeast(320f)
        } catch (_: Exception) {}
    }

    fun handleTouchDown(xNorm: Float, yNorm: Float) {
        mainHandler.post {
            refreshScreenSize()
            val w = cachedW
            val h = cachedH
            val x = (xNorm * w).coerceIn(2f, w - 2f)
            val y = (yNorm * h).coerceIn(2f, h - 2f)
            lastX = x
            lastY = y
            downTimeMs = System.currentTimeMillis()
            try {
                val path = Path().apply {
                    moveTo(x, y)
                    lineTo((x + 0.5f).coerceAtMost(w - 1f), y)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 18L, true)
                activeStroke = stroke
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            } catch (_: Exception) {
                activeStroke = null
            }
        }
    }

    fun handleTouchMove(xNorm: Float, yNorm: Float) {
        mainHandler.post {
            val prev = activeStroke ?: return@post
            val w = cachedW
            val h = cachedH
            val x = (xNorm * w).coerceIn(2f, w - 2f)
            val y = (yNorm * h).coerceIn(2f, h - 2f)
            if (abs(x - lastX) < 1.5f && abs(y - lastY) < 1.5f) return@post
            try {
                val path = Path().apply {
                    moveTo(lastX, lastY)
                    lineTo(x, y)
                }
                val next = prev.continueStroke(path, 0L, 16L, true)
                activeStroke = next
                lastX = x
                lastY = y
                dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, null)
            } catch (_: Exception) {
                activeStroke = null
            }
        }
    }

    fun handleTouchUp(xNorm: Float, yNorm: Float) {
        mainHandler.post {
            val prev = activeStroke
            activeStroke = null
            val w = cachedW
            val h = cachedH
            val x = (xNorm * w).coerceIn(2f, w - 2f)
            val y = (yNorm * h).coerceIn(2f, h - 2f)
            if (prev == null) return@post
            try {
                val heldMs = System.currentTimeMillis() - downTimeMs
                val endDur = if (heldMs < 48L) (50L - heldMs).coerceIn(16L, 48L) else 16L
                val path = Path().apply {
                    moveTo(lastX, lastY)
                    lineTo(x, y)
                }
                val endStroke = prev.continueStroke(path, 0L, endDur, false)
                dispatchGesture(GestureDescription.Builder().addStroke(endStroke).build(), null, null)
            } catch (_: Exception) {}
        }
    }

    fun dispatchTap(xNorm: Float, yNorm: Float, durationMs: Int) {
        mainHandler.post {
            refreshScreenSize()
            val w = cachedW
            val h = cachedH
            val x = (xNorm * w).coerceIn(2f, w - 2f)
            val y = (yNorm * h).coerceIn(2f, h - 2f)
            val path = Path().apply {
                moveTo(x, y)
                lineTo((x + 0.5f).coerceAtMost(w - 1f), y)
            }
            val dur = durationMs.coerceIn(50, 140).toLong()
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) {
        mainHandler.post {
            refreshScreenSize()
            val w = cachedW
            val h = cachedH
            val sx = (x1 * w).coerceIn(2f, w - 2f)
            val sy = (y1 * h).coerceIn(2f, h - 2f)
            val ex = (x2 * w).coerceIn(2f, w - 2f)
            val ey = (y2 * h).coerceIn(2f, h - 2f)
            val path = Path().apply {
                moveTo(sx, sy)
                lineTo(ex, ey)
            }
            val dur = durationMs.coerceIn(120, 400).toLong()
            val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }
    }

    companion object {
        @Volatile private var instance: RemoteControlAccessibilityService? = null
        val isRunning: Boolean get() = instance != null

        fun performTouchDown(xNorm: Float, yNorm: Float) { instance?.handleTouchDown(xNorm, yNorm) }
        fun performTouchMove(xNorm: Float, yNorm: Float) { instance?.handleTouchMove(xNorm, yNorm) }
        fun performTouchUp(xNorm: Float, yNorm: Float) { instance?.handleTouchUp(xNorm, yNorm) }
        fun performTap(xNorm: Float, yNorm: Float, durationMs: Int) { instance?.dispatchTap(xNorm, yNorm, durationMs) }
        fun performSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int) { instance?.dispatchSwipe(x1, y1, x2, y2, durationMs) }
        fun performBack() { instance?.let { it.mainHandler.post { it.performGlobalAction(GLOBAL_ACTION_BACK) } } }
        fun performHome() { instance?.let { it.mainHandler.post { it.performGlobalAction(GLOBAL_ACTION_HOME) } } }
        fun performRecents() { instance?.let { it.mainHandler.post { it.performGlobalAction(GLOBAL_ACTION_RECENTS) } } }
    }
}
