package com.aetherbot.kakele

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.webkit.JavascriptInterface
import android.webkit.WebView

class BotService : AccessibilityService() {

    companion object {
        private const val PREFS_NAME = "kakele_bot_calibration"

        @Volatile
        private var instance: BotService? = null

        val isRunning: Boolean
            get() = instance != null

        fun requestShowHud() {
            instance?.showHudSafe()
        }

        fun requestHideHud() {
            instance?.hideHudSafe()
        }
    }

    private lateinit var windowManager: WindowManager
    private var hudWebView: WebView? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var calibrationView: View? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isLoopActive = false
    private var nextAvailableTapTime = 0L
    private var captureIntervalMs = 350L

    private var isMinimized = false
    private var expandedHeightPx = 0

    private val engine: BestiaryEngine by lazy {
        BestiaryEngine(
            onTap = { x, y, durationMs -> performTap(x, y, durationMs) },
            onKillCountUpdated = { current, goal ->
                evalJs("updateBestiaryProgress($current, $goal)")
            },
            onGoalReached = {
                evalJs("updateBestiaryStatus('Meta concluída!')")
                playAlertBeep()
                stopLoopIfIdle()
            },
            onStatusChanged = { status ->
                val safe = status.replace("'", "\\'")
                evalJs("updateBestiaryStatus('$safe')")
            },
            onHurStatusChanged = { status ->
                val safe = status.replace("'", "\\'")
                evalJs("updateHurStatus('$safe')")
            },
            onAtkSStatusChanged = { status ->
                val safe = status.replace("'", "\\'")
                evalJs("updateAtkSStatus('$safe')")
            }
        )
    }

    private val frameLoop: Runnable = object : Runnable {
        override fun run() {
            if (!isLoopActive || !isAnyFeatureActive()) return
            captureAndProcess()
        }
    }

    private fun isAnyFeatureActive(): Boolean {
        return !engine.isPaused && (engine.isRunning || engine.isAutoHurEnabled || engine.isAutoAtkSEnabled)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadSavedCalibrations()
        showHudSafe()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopAllInternal()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        stopAllInternal()
        hideHudSafe()
        calibrationView?.let { runCatching { windowManager.removeView(it) } }
        calibrationView = null
    }

    private fun saveCalibration(pointName: String, pt: PointF) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putFloat("${pointName}_x", pt.x)
            .putFloat("${pointName}_y", pt.y)
            .apply()
    }

    private fun loadSavedCalibrations() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        fun readPoint(name: String): PointF {
            val x = prefs.getFloat("${name}_x", 0f)
            val y = prefs.getFloat("${name}_y", 0f)
            return PointF(x, y)
        }
        engine.hurButton = readPoint("hurBtn")
        engine.atkSButton = readPoint("atkSBtn")
        engine.chaseButton = readPoint("chaseBtn")
        engine.patrolPointA = readPoint("patrolA")
        engine.patrolPointB = readPoint("patrolB")
        engine.attackButton = readPoint("attackBtn")
    }

    private fun stopAllInternal() {
        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        engine.stop()
        engine.setAutoHur(false)
        engine.setAutoAtkS(false)
    }

    private fun ensureLoopRunning() {
        if (!isLoopActive) {
            captureIntervalMs = 350L
            isLoopActive = true
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.post(frameLoop)
        }
    }

    private fun stopLoopIfIdle() {
        if (!isAnyFeatureActive()) {
            isLoopActive = false
            mainHandler.removeCallbacks(frameLoop)
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun showHudSafe() {
        mainHandler.post {
            if (!Settings.canDrawOverlays(this)) return@post
            if (hudWebView != null) return@post
            showHud()
        }
    }

    private fun hideHudSafe() {
        mainHandler.post {
            stopAllInternal()
            hudWebView?.let {
                runCatching { windowManager.removeView(it) }
                runCatching { it.destroy() }
            }
            hudWebView = null
            hudParams = null
            isMinimized = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showHud() {
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/hud.html")
        }

        val dm = resources.displayMetrics
        val initW = dp(255).coerceAtMost((dm.widthPixels * 0.48f).toInt())
        val initH = dp(265).coerceAtMost((dm.heightPixels * 0.74f).toInt())
        expandedHeightPx = initH

        val startX = (dm.widthPixels * 0.27f).toInt().coerceAtMost((dm.widthPixels - initW).coerceAtLeast(0))

        val params = WindowManager.LayoutParams(
            initW,
            initH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = dp(8)
        }

        hudWebView = webView
        hudParams = params
        windowManager.addView(webView, params)
    }

    private fun captureAndProcess() {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(screenshot: ScreenshotResult) {
                    val hwBitmap = Bitmap.wrapHardwareBuffer(
                        screenshot.hardwareBuffer,
                        screenshot.colorSpace
                    )
                    screenshot.hardwareBuffer.close()

                    if (hwBitmap != null) {
                        val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                        hwBitmap.recycle()
                        if (swBitmap != null) {
                            engine.processFrame(swBitmap)
                            swBitmap.recycle()
                        }
                    }
                    if (isLoopActive && isAnyFeatureActive()) {
                        mainHandler.postDelayed(frameLoop, captureIntervalMs)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        captureIntervalMs = (captureIntervalMs + 100L).coerceAtMost(1050L)
                    }
                    if (isLoopActive && isAnyFeatureActive()) {
                        mainHandler.postDelayed(frameLoop, 220L)
                    }
                }
            }
        )
    }

    private fun performTap(x: Float, y: Float, durationMs: Long = 60L) {
        val now = System.currentTimeMillis()
        val delay = (nextAvailableTapTime - now).coerceAtLeast(0L)
        nextAvailableTapTime = maxOf(now, nextAvailableTapTime) + durationMs + 120L

        mainHandler.postDelayed({
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }, delay)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openCalibrationOverlay(pointName: String) {
        mainHandler.post {
            calibrationView?.let { runCatching { windowManager.removeView(it) } }

            val overlay = View(this).apply {
                setBackgroundColor(Color.argb(60, 0, 200, 255))
                setOnTouchListener { v, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        val pt = PointF(event.rawX, event.rawY)
                        when (pointName) {
                            "patrolA" -> engine.patrolPointA = pt
                            "patrolB" -> engine.patrolPointB = pt
                            "attackBtn" -> engine.attackButton = pt
                            "chaseBtn" -> engine.chaseButton = pt
                            "hurBtn" -> engine.hurButton = pt
                            "atkSBtn" -> engine.atkSButton = pt
                        }
                        saveCalibration(pointName, pt)
                        runCatching { windowManager.removeView(v) }
                        calibrationView = null
                        evalJs("markCalibrated('$pointName')")
                        evalJs("updateBestiaryStatus('$pointName salvo (${pt.x.toInt()},${pt.y.toInt()})!')")
                    }
                    true
                }
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT
            )

            calibrationView = overlay
            windowManager.addView(overlay, params)
            evalJs("updateBestiaryStatus('Toque no botão $pointName na tela!')")
        }
    }

    private fun evalJs(script: String) {
        mainHandler.post {
            hudWebView?.evaluateJavascript(script, null)
        }
    }

    private fun playAlertBeep() {
        try {
            ToneGenerator(AudioManager.STREAM_ALARM, 90)
                .startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
        } catch (_: Exception) {}
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun onHudReady() {
            mainHandler.post {
                if (engine.hurButton.x > 0f) evalJs("markCalibrated('hurBtn')")
                if (engine.atkSButton.x > 0f) evalJs("markCalibrated('atkSBtn')")
                if (engine.chaseButton.x > 0f) evalJs("markCalibrated('chaseBtn')")
                if (engine.patrolPointA.x > 0f) evalJs("markCalibrated('patrolA')")
                if (engine.patrolPointB.x > 0f) evalJs("markCalibrated('patrolB')")
                if (engine.attackButton.x > 0f) evalJs("markCalibrated('attackBtn')")
            }
        }

        @JavascriptInterface
        fun dragHud(dx: Int, dy: Int) {
            mainHandler.post {
                val params = hudParams ?: return@post
                val view = hudWebView ?: return@post
                val dm = resources.displayMetrics
                val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
                val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
                params.x = (params.x + dx).coerceIn(0, maxX)
                params.y = (params.y + dy).coerceIn(0, maxY)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

        @JavascriptInterface
        fun resizeHud(dw: Int, dh: Int) {
            mainHandler.post {
                val params = hudParams ?: return@post
                val view = hudWebView ?: return@post
                val dm = resources.displayMetrics

                val minW = dp(205)
                val maxW = (dm.widthPixels * 0.90f).toInt().coerceAtLeast(minW)
                val newW = (params.width + dw).coerceIn(minW, maxW)
                params.width = newW

                if (!isMinimized) {
                    val minH = dp(95)
                    val maxH = (dm.heightPixels * 0.90f).toInt().coerceAtLeast(minH)
                    val newH = (params.height + dh).coerceIn(minH, maxH)
                    params.height = newH
                    expandedHeightPx = newH
                }

                val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
                val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
                params.x = params.x.coerceIn(0, maxX)
                params.y = params.y.coerceIn(0, maxY)

                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

        @JavascriptInterface
        fun setMinimized(minimized: Boolean) {
            mainHandler.post {
                val params = hudParams ?: return@post
                val view = hudWebView ?: return@post
                isMinimized = minimized
                if (minimized) {
                    if (params.height > dp(50)) {
                        expandedHeightPx = params.height
                    }
                    params.height = dp(38)
                } else {
                    val dm = resources.displayMetrics
                    val fallback = dp(265).coerceAtMost((dm.heightPixels * 0.74f).toInt())
                    params.height = if (expandedHeightPx > dp(50)) expandedHeightPx else fallback
                }
                val dm = resources.displayMetrics
                val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
                params.y = params.y.coerceIn(0, maxY)
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

        @JavascriptInterface
        fun closeHud() {
            hideHudSafe()
        }

        @JavascriptInterface
        fun startBestiary(goal: Int) {
            mainHandler.post {
                engine.start(goal)
                ensureLoopRunning()
            }
        }

        @JavascriptInterface
        fun stopBestiary() {
            mainHandler.post {
                engine.stop()
                stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun toggleHur(enabled: Boolean) {
            mainHandler.post {
                engine.setAutoHur(enabled)
                if (enabled) ensureLoopRunning() else stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun toggleAtkS(enabled: Boolean) {
            mainHandler.post {
                engine.setAutoAtkS(enabled)
                if (enabled) ensureLoopRunning() else stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun togglePause(paused: Boolean) {
            mainHandler.post {
                engine.setPaused(paused)
                if (paused) {
                    isLoopActive = false
                    mainHandler.removeCallbacks(frameLoop)
                } else if (isAnyFeatureActive()) {
                    ensureLoopRunning()
                }
            }
        }

        @JavascriptInterface
        fun startPointCalibration(pointName: String) {
            openCalibrationOverlay(pointName)
        }
    }
}
