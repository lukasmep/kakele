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
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.webkit.JavascriptInterface
import android.webkit.WebView

class BotService : AccessibilityService() {

    private lateinit var windowManager: WindowManager
    private var hudWebView: WebView? = null
    private var calibrationView: View? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var isLoopActive = false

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
            mainHandler.postDelayed(this, 450L)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        showHud()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {
        engine.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        hudWebView?.let { windowManager.removeView(it) }
        calibrationView?.let { windowManager.removeView(it) }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showHud() {
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            setBackgroundColor(Color.argb(210, 20, 20, 28))
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/hud.html")
        }

        val params = WindowManager.LayoutParams(
            520,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 20
            y = 120
        }

        hudWebView = webView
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
                    // Ignora falhas momentâneas de captura entre frames
                }
            }
        )
    }

    private fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        dispatchGesture(gesture, null, null)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openCalibrationOverlay(pointName: String) {
        mainHandler.post {
            calibrationView?.let { windowManager.removeView(it) }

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
                        windowManager.removeView(v)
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
                isLoopActive = false
                mainHandler.removeCallbacks(frameLoop)
                engine.stop()
            }
        }

        @JavascriptInterface
        fun startPointCalibration(pointName: String) {
            openCalibrationOverlay(pointName)
        }
    }
}
