// z:\ba-noi\android\app\src\main\java\com\banoi\remote\RemoteControlService.kt
package com.banoi.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class RemoteControlService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: RemoteControlService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var windowManager: WindowManager? = null
    private var pointerOverlay: PointerOverlayView? = null
    private val hidePointerRunnable = Runnable { pointerOverlay?.hide() }

    // Continuous real-time touch state (API 26+ continueStroke)
    private var activeStroke: GestureDescription.StrokeDescription? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private val autoReleaseRunnable = Runnable { forceTouchUp() }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        setupPointerOverlay()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        super.onDestroy()
        forceTouchUp()
        teardownPointerOverlay()
        instance = null
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    // Immediate finger-down on mousedown (zero wait for mouseup)
    fun onTouchDown(normX: Float, normY: Float) {
        val (w, h) = getScreenSize()
        val x = (normX.coerceIn(0f, 1f) * w)
        val y = (normY.coerceIn(0f, 1f) * h)

        mainHandler.post {
            mainHandler.removeCallbacks(autoReleaseRunnable)
            lastTouchX = x
            lastTouchY = y
            showFeedbackRipple(x, y, Color.parseColor("#22C55E"), 280L)

            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 16L, true)
            activeStroke = stroke
            dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)

            // Safety auto-release in case UDP touch_up packet drops
            mainHandler.postDelayed(autoReleaseRunnable, 450L)
        }
    }

    // Real-time 60Hz finger tracking
    fun onTouchMove(normX: Float, normY: Float) {
        val (w, h) = getScreenSize()
        val x = (normX.coerceIn(0f, 1f) * w)
        val y = (normY.coerceIn(0f, 1f) * h)

        mainHandler.post {
            val prev = activeStroke ?: return@post
            mainHandler.removeCallbacks(autoReleaseRunnable)

            val path = Path().apply {
                moveTo(lastTouchX, lastTouchY)
                lineTo(x, y)
            }
            lastTouchX = x
            lastTouchY = y

            val next = prev.continueStroke(path, 0L, 16L, true)
            activeStroke = next
            dispatchGesture(GestureDescription.Builder().addStroke(next).build(), null, null)

            mainHandler.postDelayed(autoReleaseRunnable, 450L)
        }
    }

    // Instant finger-up
    fun onTouchUp(normX: Float, normY: Float) {
        val (w, h) = getScreenSize()
        val x = (normX.coerceIn(0f, 1f) * w)
        val y = (normY.coerceIn(0f, 1f) * h)

        mainHandler.post {
            mainHandler.removeCallbacks(autoReleaseRunnable)
            val prev = activeStroke ?: return@post
            activeStroke = null

            val path = Path().apply {
                moveTo(lastTouchX, lastTouchY)
                lineTo(x, y)
            }
            val end = prev.continueStroke(path, 0L, 16L, false)
            dispatchGesture(GestureDescription.Builder().addStroke(end).build(), null, null)
        }
    }

    private fun forceTouchUp() {
        val prev = activeStroke ?: return
        activeStroke = null
        val path = Path().apply { moveTo(lastTouchX, lastTouchY) }
        val end = prev.continueStroke(path, 0L, 16L, false)
        dispatchGesture(GestureDescription.Builder().addStroke(end).build(), null, null)
    }

    fun dispatchSwipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val (w, h) = getScreenSize()
        val sx = x1.coerceIn(0f, 1f) * w
        val sy = y1.coerceIn(0f, 1f) * h
        val ex = x2.coerceIn(0f, 1f) * w
        val ey = y2.coerceIn(0f, 1f) * h
        val dur = durationMs.coerceIn(60L, 500L)

        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(ex, ey)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
        dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
    }

    fun showGuidePointer(normX: Float, normY: Float) {
        val (w, h) = getScreenSize()
        val x = normX.coerceIn(0f, 1f) * w
        val y = normY.coerceIn(0f, 1f) * h
        mainHandler.post {
            mainHandler.removeCallbacks(hidePointerRunnable)
            pointerOverlay?.showGuide(x, y)
            mainHandler.postDelayed(hidePointerRunnable, 4500L)
        }
    }

    fun hideGuidePointer() {
        mainHandler.post {
            mainHandler.removeCallbacks(hidePointerRunnable)
            pointerOverlay?.hide()
        }
    }

    private fun showFeedbackRipple(x: Float, y: Float, color: Int, durationMs: Long) {
        mainHandler.removeCallbacks(hidePointerRunnable)
        pointerOverlay?.showTapPulse(x, y, color)
        mainHandler.postDelayed(hidePointerRunnable, durationMs)
    }

    fun performNavAction(action: String) {
        when (action) {
            "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
            "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
            "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
            "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
            "lock" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
                }
            }
            "vol_up" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustVolume(AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            }
            "vol_down" -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustVolume(AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            }
        }
    }

    fun inputText(text: String) {
        mainHandler.post {
            val root = rootInActiveWindow ?: return@post
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) {
                val existing = focused.text?.toString() ?: ""
                val args = Bundle().apply {
                    putCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                        existing + text
                    )
                }
                val ok = focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                if (!ok) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("banoi", text))
                    focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                }
            }
        }
    }

    private fun setupPointerOverlay() {
        try {
            windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            pointerOverlay = PointerOverlayView(this)
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            windowManager?.addView(pointerOverlay, params)
        } catch (_: Exception) {
        }
    }

    private fun teardownPointerOverlay() {
        try {
            if (pointerOverlay != null) {
                windowManager?.removeView(pointerOverlay)
                pointerOverlay = null
            }
        } catch (_: Exception) {
        }
    }

    private class PointerOverlayView(context: Context) : View(context) {
        private var visible = false
        private var cx = 0f
        private var cy = 0f
        private var isGuide = false

        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 10f
            color = Color.parseColor("#EF4444")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#44EF4444")
        }
        private val labelBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CCDC2626")
        }
        private val labelTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 42f
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        fun showGuide(x: Float, y: Float) {
            cx = x
            cy = y
            isGuide = true
            ringPaint.color = Color.parseColor("#EF4444")
            fillPaint.color = Color.parseColor("#44EF4444")
            visible = true
            invalidate()
        }

        fun showTapPulse(x: Float, y: Float, color: Int) {
            cx = x
            cy = y
            isGuide = false
            ringPaint.color = color
            fillPaint.color = (color and 0x00FFFFFF) or 0x33000000
            visible = true
            invalidate()
        }

        fun hide() {
            visible = false
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!visible) return

            val radius = if (isGuide) 56f else 36f
            canvas.drawCircle(cx, cy, radius, fillPaint)
            canvas.drawCircle(cx, cy, radius, ringPaint)

            if (isGuide) {
                val label = "Bà bấm vào đây"
                val textW = labelTextPaint.measureText(label)
                val boxLeft = (cx - textW / 2f - 24f).coerceIn(16f, width - textW - 64f)
                val boxTop = if (cy > 160f) cy - 135f else cy + 75f
                canvas.drawRoundRect(
                    boxLeft,
                    boxTop,
                    boxLeft + textW + 48f,
                    boxTop + 68f,
                    18f,
                    18f,
                    labelBgPaint
                )
                canvas.drawText(label, boxLeft + textW / 2f + 24f, boxTop + 48f, labelTextPaint)
            }
        }
    }
}
