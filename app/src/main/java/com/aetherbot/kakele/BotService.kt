package com.aetherbot.kakele

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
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

    private var isMinimized = false
    private var expandedHeightPx = 0

    private val engine by lazy {
        BestiaryEngine(
            onTap = { x, y -> performTap(x, y) },
            onKillCountUpdated = { current, goal ->
                evalJs("updateBestiaryProgress($current, $goal)")
            },
            onGoalReached = {
                evalJs("updateBestiaryStatus('Meta concluída!')")
                playAlertBeep()
            },
            onStatusChanged = { status ->
                val safe = status.replace("'", "\\'")
                evalJs("updateBestiaryStatus('$safe')")
            }
        )
    }

    private val frameLoop = object : Runnable {
        override fun run() {
            if (!isLoopActive || !engine.isRunning) return
            captureAndProcess()
            mainHandler.postDelayed(this, 1050L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        showHudSafe()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {
        stopBotInternal()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        stopBotInternal()
        hideHudSafe()
        calibrationView?.let { runCatching { windowManager.removeView(it) } }
        calibrationView = null
    }

    private fun stopBotInternal() {
        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        engine.stop()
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
            stopBotInternal()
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
        val initW = dp(200).coerceAtMost((dm.widthPixels * 0.45f).toInt())
        val initH = dp(230).coerceAtMost((dm.heightPixels * 0.65f).toInt())
        expandedHeightPx = initH

        val params = WindowManager.LayoutParams(
            initW,
            initH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(48)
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
                }

                override fun onFailure(errorCode: Int) {
                    // Ignora falhas momentâneas de captura
                }
            }
        )
    }

    private fun performTap(x: Float, y: Float) {
        val now = System.currentTimeMillis()
        val delay = (nextAvailableTapTime - now).coerceAtLeast(0L)
        nextAvailableTapTime = maxOf(now, nextAvailableTapTime) + 190L

        mainHandler.postDelayed({
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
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
                        }
                        runCatching { windowManager.removeView(v) }
                        calibrationView = null
                        evalJs("updateBestiaryStatus('Ponto $pointName salvo!')")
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
            evalJs("updateBestiaryStatus('Toque no local de $pointName')")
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

                val minW = dp(135)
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
                    val fallback = dp(230).coerceAtMost((dm.heightPixels * 0.65f).toInt())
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
                if (!isLoopActive) {
                    isLoopActive = true
                    mainHandler.post(frameLoop)
                }
            }
        }

        @JavascriptInterface
        fun stopBestiary() {
            mainHandler.post {
                stopBotInternal()
            }
        }

        @JavascriptInterface
        fun startPointCalibration(pointName: String) {
            openCalibrationOverlay(pointName)
        }
    }
}
