package com.aetherbot.kakele

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.os.Build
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
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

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
    private val workerExecutor = Executors.newSingleThreadExecutor()
    private val isProcessingFrame = AtomicBoolean(false)
    private val tapToken = Any()
    @Volatile
    private var isCalibrating = false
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
            },
            onTaskKill = { taskKey ->
                incrementTaskCount(taskKey)
            },
            onVitalsUpdated = { hpPct, mpPct ->
                evalJs("updateVitalsUi($hpPct, $mpPct)")
            },
            onLowHpAlert = {
                playAlertBeep()
                evalJs("updateBestiaryStatus('ALERTA: HP CRÍTICO!')")
            },
            onButtonRelocated = { key, x, y ->
                saveCalibration(key, PointF(x, y))
                evalJs("updateBestiaryStatus('$key achado em (${x.toInt()},${y.toInt()})!')")
            }
        )
    }

    private val frameLoop: Runnable = object : Runnable {
        override fun run() {
            if (!isLoopActive || isCalibrating || engine.isPaused || !isAnyFeatureActive()) return
            captureAndProcess()
        }
    }

    // Mantém o WebView do HUD sempre acordado no HyperOS/MIUI quando o Kakele está em primeiro plano
    private val hudKeepAlive: Runnable = object : Runnable {
        override fun run() {
            val wv = hudWebView ?: return
            runCatching {
                wv.onResume()
                wv.resumeTimers()
                wv.postInvalidate()
            }
            mainHandler.postDelayed(this, 3500L)
        }
    }

    private fun isAnyFeatureActive(): Boolean {
        return !engine.isPaused && (
            engine.isRunning ||
                engine.isAutoHurEnabled ||
                engine.isAutoAtkSEnabled ||
                engine.isAutoAtkEnabled ||
                engine.isWaypointsEnabled ||
                engine.isHealingActive()
            )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        loadSavedSettings()
        showHudSafe()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            val view = hudWebView ?: return@post
            val params = hudParams ?: return@post
            val dm = resources.displayMetrics
            params.width = params.width.coerceIn(dp(220), (dm.widthPixels * 0.92f).toInt().coerceAtLeast(dp(220)))
            if (!isMinimized) {
                params.height = params.height.coerceIn(dp(120), (dm.heightPixels * 0.90f).toInt().coerceAtLeast(dp(120)))
                expandedHeightPx = params.height
            }
            val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
            val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
            params.x = params.x.coerceIn(0, maxX)
            params.y = params.y.coerceIn(0, maxY)
            runCatching {
                windowManager.updateViewLayout(view, params)
                view.onResume()
                view.resumeTimers()
                view.invalidate()
            }
        }
    }

    override fun onInterrupt() {
        stopAllInternal()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        runCatching { workerExecutor.shutdownNow() }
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

    private fun loadSavedSettings() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        fun readPoint(name: String): PointF {
            val x = prefs.getFloat("${name}_x", 0f)
            val y = prefs.getFloat("${name}_y", 0f)
            return PointF(x, y)
        }
        engine.hurButton = readPoint("hurBtn")
        engine.atkSButton = readPoint("atkSBtn")
        engine.chaseButton = readPoint("chaseBtn")
        engine.attackButton = readPoint("attackBtn")
        engine.healSpellButton = readPoint("healSpellBtn")
        engine.hpPotButton = readPoint("hpPotBtn")
        engine.mpPotButton = readPoint("mpPotBtn")
        engine.touchpadCenter = readPoint("touchpadCenter")
        engine.minimapCenter = readPoint("minimapCenter")

        engine.healSpellThreshold = prefs.getInt("heal_spell_thr", 75)
        engine.hpPotThreshold = prefs.getInt("hp_pot_thr", 50)
        engine.mpPotThreshold = prefs.getInt("mp_pot_thr", 45)
        engine.lowHpAlertThreshold = prefs.getInt("low_hp_alert_thr", 30)
        engine.isLowHpAlertEnabled = prefs.getBoolean("low_hp_alert_on", false)

        // Carrega os desenhos (templates 12x12) salvos de cada magia/poção
        val keys = arrayOf("hurBtn", "atkSBtn", "chaseBtn", "attackBtn", "healSpellBtn", "hpPotBtn", "mpPotBtn")
        for (k in keys) {
            val saved = prefs.getString("tpl_$k", null)
            if (!saved.isNullOrEmpty()) {
                val arr = decodeTemplate(saved)
                if (arr != null) engine.setButtonTemplate(k, arr)
            }
        }
    }

    private fun encodeTemplate(arr: IntArray): String {
        return arr.joinToString(",")
    }

    private fun decodeTemplate(str: String): IntArray? {
        return runCatching {
            val parts = str.split(",")
            if (parts.size != 144) return null
            IntArray(144) { i -> parts[i].toInt() }
        }.getOrNull()
    }

    private fun saveButtonTemplate(pointName: String, template: IntArray) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("tpl_$pointName", encodeTemplate(template)).apply()
    }

    private fun captureAndSaveIconTemplate(pointName: String, pt: PointF, attempt: Int = 1) {
        val delayMs = if (attempt == 1) 350L else 700L
        mainHandler.postDelayed({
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
                                val tpl = extractIconTemplate(swBitmap, pt.x.toInt(), pt.y.toInt())
                                swBitmap.recycle()
                                if (tpl != null) {
                                    engine.setButtonTemplate(pointName, tpl)
                                    saveButtonTemplate(pointName, tpl)
                                    evalJs("markCalibrated('$pointName', true)")
                                    evalJs("updateBestiaryStatus('$pointName + imagem salvos!')")
                                    finishCalibrationAndResume()
                                    return
                                }
                            }
                        }
                        evalJs("updateBestiaryStatus('$pointName salvo (sem imagem)')")
                        finishCalibrationAndResume()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (attempt < 4) {
                            evalJs("updateBestiaryStatus('Lendo imagem ($attempt/4)...')")
                            captureAndSaveIconTemplate(pointName, pt, attempt + 1)
                        } else {
                            evalJs("updateBestiaryStatus('$pointName salvo (erro leitura $errorCode)')")
                            finishCalibrationAndResume()
                        }
                    }
                }
            )
        }, delayMs)
    }

    private fun finishCalibrationAndResume() {
        isCalibrating = false
        if (isAnyFeatureActive()) {
            ensureLoopRunning()
        }
    }

    private fun captureMinimapWaypointWithRetry(attempt: Int = 1) {
        val delayMs = if (attempt == 1) 180L else 650L
        mainHandler.postDelayed({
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
                                val tpl = engine.extractMinimapTemplate(swBitmap)
                                swBitmap.recycle()
                                if (tpl != null) {
                                    val encoded = tpl.joinToString(",")
                                    evalJs("onMinimapWpCaptured(${JSONObject.quote(encoded)})")
                                    finishCalibrationAndResume()
                                    return
                                }
                            }
                        }
                        evalJs("updateBestiaryStatus('Erro ao ler minimapa!')")
                        finishCalibrationAndResume()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (attempt < 4) {
                            evalJs("updateBestiaryStatus('Salvando posição ($attempt/4)...')")
                            captureMinimapWaypointWithRetry(attempt + 1)
                        } else {
                            evalJs("updateBestiaryStatus('Erro ao capturar posição ($errorCode)')")
                            finishCalibrationAndResume()
                        }
                    }
                }
            )
        }, delayMs)
    }

    private fun extractIconTemplate(frame: Bitmap, cx: Int, cy: Int): IntArray? {
        val w = frame.width
        val h = frame.height
        val grid = 12
        val patchSize = (h * 0.040f).toInt().coerceIn(32, 64)
        val half = patchSize / 2
        val x0 = cx - half
        val y0 = cy - half
        if (x0 < 0 || y0 < 0 || x0 + patchSize >= w || y0 + patchSize >= h) return null

        val out = IntArray(grid * grid)
        val step = patchSize.toFloat() / grid.toFloat()
        var idx = 0
        for (gy in 0 until grid) {
            val py = (y0 + (gy + 0.5f) * step).toInt().coerceIn(0, h - 1)
            for (gx in 0 until grid) {
                val px = (x0 + (gx + 0.5f) * step).toInt().coerceIn(0, w - 1)
                out[idx++] = frame.getPixel(px, py)
            }
        }
        return out
    }

    private fun getHealingConfigJson(): String {
        val obj = JSONObject()
        obj.put("healSpellOn", engine.isHealSpellEnabled)
        obj.put("healSpellThr", engine.healSpellThreshold)
        obj.put("hpPotOn", engine.isHpPotEnabled)
        obj.put("hpPotThr", engine.hpPotThreshold)
        obj.put("mpPotOn", engine.isMpPotEnabled)
        obj.put("mpPotThr", engine.mpPotThreshold)
        obj.put("lowHpAlertOn", engine.isLowHpAlertEnabled)
        obj.put("lowHpAlertThr", engine.lowHpAlertThreshold)
        return obj.toString()
    }

    private fun getTasksJson(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val obj = JSONObject()
        obj.put("porco", prefs.getInt("task_count_porco", 0))
        obj.put("autoatk", prefs.getInt("task_count_autoatk", 0))
        return obj.toString()
    }

    private fun incrementTaskCount(taskKey: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val prefKey = "task_count_$taskKey"
        val updated = prefs.getInt(prefKey, 0) + 1
        prefs.edit().putInt(prefKey, updated).apply()
        val json = getTasksJson()
        evalJs("updateTasksUi(${JSONObject.quote(json)})")
    }

    private fun stopAllInternal() {
        isLoopActive = false
        nextAvailableTapTime = 0L
        mainHandler.removeCallbacks(frameLoop)
        mainHandler.removeCallbacksAndMessages(tapToken)
        engine.stop()
        engine.setAutoHur(false)
        engine.setAutoAtkS(false)
        engine.setAutoAtk(false)
        engine.setWaypointsEnabled(false)
        engine.isHealSpellEnabled = false
        engine.isHpPotEnabled = false
        engine.isMpPotEnabled = false
    }

    private fun autoUnpauseIfNeeded() {
        if (engine.isPaused) {
            engine.setPaused(false)
            evalJs("syncPauseUi(false)")
        }
    }

    private fun ensureLoopRunning(forceRestart: Boolean = false) {
        if (engine.isPaused || isCalibrating) return
        if (!isLoopActive || forceRestart) {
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
            mainHandler.removeCallbacks(hudKeepAlive)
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

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun showHud() {
        val webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            setBackgroundColor(Color.TRANSPARENT)
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
            }
            setOnTouchListener { v, event ->
                if (event.action == MotionEvent.ACTION_DOWN) {
                    (v as? WebView)?.let { wv ->
                        wv.onResume()
                        wv.resumeTimers()
                    }
                }
                false
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            loadUrl("file:///android_asset/hud.html")
            onResume()
            resumeTimers()
        }

        val dm = resources.displayMetrics
        val initW = dp(285).coerceAtMost((dm.widthPixels * 0.56f).toInt())
        val initH = dp(268).coerceAtMost((dm.heightPixels * 0.78f).toInt())
        expandedHeightPx = initH

        val startX = (dm.widthPixels * 0.24f).toInt().coerceAtMost((dm.widthPixels - initW).coerceAtLeast(0))

        val params = WindowManager.LayoutParams(
            initW,
            initH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = startX
            y = dp(10)
        }

        hudWebView = webView
        hudParams = params
        windowManager.addView(webView, params)
        mainHandler.removeCallbacks(hudKeepAlive)
        mainHandler.postDelayed(hudKeepAlive, 3500L)
    }

    private fun captureAndProcess() {
        if (isCalibrating || engine.isPaused) return
        if (!isProcessingFrame.compareAndSet(false, true)) {
            if (isLoopActive && isAnyFeatureActive()) {
                mainHandler.postDelayed(frameLoop, 150L)
            }
            return
        }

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
                            workerExecutor.execute {
                                try {
                                    if (!engine.isPaused && !isCalibrating) {
                                        engine.processFrame(swBitmap)
                                    }
                                } finally {
                                    swBitmap.recycle()
                                    isProcessingFrame.set(false)
                                    mainHandler.post {
                                        if (isLoopActive && !isCalibrating && !engine.isPaused && isAnyFeatureActive()) {
                                            mainHandler.postDelayed(frameLoop, captureIntervalMs)
                                        }
                                    }
                                }
                            }
                            return
                        }
                    }
                    isProcessingFrame.set(false)
                    if (isLoopActive && !isCalibrating && !engine.isPaused && isAnyFeatureActive()) {
                        mainHandler.postDelayed(frameLoop, captureIntervalMs)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    isProcessingFrame.set(false)
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        captureIntervalMs = (captureIntervalMs + 100L).coerceAtMost(1050L)
                    }
                    if (isLoopActive && !isCalibrating && !engine.isPaused && isAnyFeatureActive()) {
                        mainHandler.postDelayed(frameLoop, 250L)
                    }
                }
            }
        )
    }

    private fun performTap(x: Float, y: Float, durationMs: Long = 60L) {
        if (engine.isPaused || isCalibrating) return
        val now = System.currentTimeMillis()
        val delay = (nextAvailableTapTime - now).coerceAtLeast(0L)
        nextAvailableTapTime = maxOf(now, nextAvailableTapTime) + durationMs + 120L

        mainHandler.postAtTime({
            if (engine.isPaused || isCalibrating) return@postAtTime
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        }, tapToken, android.os.SystemClock.uptimeMillis() + delay)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openCalibrationOverlay(pointName: String) {
        mainHandler.post {
            isCalibrating = true
            isLoopActive = false
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.removeCallbacksAndMessages(tapToken)
            calibrationView?.let { runCatching { windowManager.removeView(it) } }

            val overlay = View(this).apply {
                setBackgroundColor(Color.argb(60, 0, 200, 255))
                setOnTouchListener { v, event ->
                    if (event.action == MotionEvent.ACTION_DOWN) {
                        val pt = PointF(event.rawX, event.rawY)
                        when (pointName) {
                            "attackBtn" -> engine.attackButton = pt
                            "chaseBtn" -> engine.chaseButton = pt
                            "hurBtn" -> engine.hurButton = pt
                            "atkSBtn" -> engine.atkSButton = pt
                            "healSpellBtn" -> engine.healSpellButton = pt
                            "hpPotBtn" -> engine.hpPotButton = pt
                            "mpPotBtn" -> engine.mpPotButton = pt
                            "touchpadCenter" -> engine.touchpadCenter = pt
                            "minimapCenter" -> engine.minimapCenter = pt
                        }
                        saveCalibration(pointName, pt)
                        runCatching { windowManager.removeView(v) }
                        calibrationView = null
                        if (pointName == "touchpadCenter" || pointName == "minimapCenter" || pointName == "chaseBtn") {
                            evalJs("markCalibrated('$pointName', false)")
                            evalJs("updateBestiaryStatus('$pointName salvo!')")
                            finishCalibrationAndResume()
                        } else {
                            evalJs("markCalibrated('$pointName', false)")
                            evalJs("updateBestiaryStatus('Salvando desenho de $pointName...')")
                            captureAndSaveIconTemplate(pointName, pt)
                        }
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

    private fun getSavedHuntsJson(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString("saved_hunts_json", "{}") ?: "{}"
    }

    private fun saveHuntsJson(jsonStr: String) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("saved_hunts_json", jsonStr).apply()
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
                if (engine.hurButton.x > 0f) evalJs("markCalibrated('hurBtn', ${engine.hasButtonTemplate("hurBtn")})")
                if (engine.atkSButton.x > 0f) evalJs("markCalibrated('atkSBtn', ${engine.hasButtonTemplate("atkSBtn")})")
                if (engine.chaseButton.x > 0f) evalJs("markCalibrated('chaseBtn', ${engine.hasButtonTemplate("chaseBtn")})")
                if (engine.attackButton.x > 0f) evalJs("markCalibrated('attackBtn', ${engine.hasButtonTemplate("attackBtn")})")
                if (engine.healSpellButton.x > 0f) evalJs("markCalibrated('healSpellBtn', ${engine.hasButtonTemplate("healSpellBtn")})")
                if (engine.hpPotButton.x > 0f) evalJs("markCalibrated('hpPotBtn', ${engine.hasButtonTemplate("hpPotBtn")})")
                if (engine.mpPotButton.x > 0f) evalJs("markCalibrated('mpPotBtn', ${engine.hasButtonTemplate("mpPotBtn")})")
                if (engine.touchpadCenter.x > 0f) evalJs("markCalibrated('touchpadCenter', false)")
                if (engine.minimapCenter.x > 0f) evalJs("markCalibrated('minimapCenter', false)")
                evalJs("updateTasksUi(${JSONObject.quote(getTasksJson())})")
                evalJs("applyHealingConfig(${JSONObject.quote(getHealingConfigJson())})")
            }
        }

        @JavascriptInterface
        fun updateHealingConfig(
            healSpellOn: Boolean,
            healSpellThr: Int,
            hpPotOn: Boolean,
            hpPotThr: Int,
            mpPotOn: Boolean,
            mpPotThr: Int,
            lowHpAlertOn: Boolean,
            lowHpAlertThr: Int
        ) {
            mainHandler.post {
                engine.isHealSpellEnabled = healSpellOn
                engine.healSpellThreshold = healSpellThr.coerceIn(10, 95)
                engine.isHpPotEnabled = hpPotOn
                engine.hpPotThreshold = hpPotThr.coerceIn(10, 95)
                engine.isMpPotEnabled = mpPotOn
                engine.mpPotThreshold = mpPotThr.coerceIn(10, 95)
                engine.isLowHpAlertEnabled = lowHpAlertOn
                engine.lowHpAlertThreshold = lowHpAlertThr.coerceIn(10, 80)

                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .putInt("heal_spell_thr", engine.healSpellThreshold)
                    .putInt("hp_pot_thr", engine.hpPotThreshold)
                    .putInt("mp_pot_thr", engine.mpPotThreshold)
                    .putInt("low_hp_alert_thr", engine.lowHpAlertThreshold)
                    .putBoolean("low_hp_alert_on", engine.isLowHpAlertEnabled)
                    .apply()

                if (healSpellOn || hpPotOn || mpPotOn || lowHpAlertOn) autoUnpauseIfNeeded()
                if (isAnyFeatureActive()) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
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

                val minW = dp(215)
                val maxW = (dm.widthPixels * 0.90f).toInt().coerceAtLeast(minW)
                val newW = (params.width + dw).coerceIn(minW, maxW)
                params.width = newW

                if (!isMinimized) {
                    val minH = dp(110)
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
                    val fallback = dp(295).coerceAtMost((dm.heightPixels * 0.78f).toInt())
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
                autoUnpauseIfNeeded()
                engine.start(goal)
                ensureLoopRunning(forceRestart = true)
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
                if (enabled) autoUnpauseIfNeeded()
                engine.setAutoHur(enabled)
                if (enabled) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun toggleAtkS(enabled: Boolean) {
            mainHandler.post {
                if (enabled) autoUnpauseIfNeeded()
                engine.setAutoAtkS(enabled)
                if (enabled) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun toggleAutoAtk(enabled: Boolean) {
            mainHandler.post {
                if (enabled) autoUnpauseIfNeeded()
                engine.setAutoAtk(enabled)
                if (enabled) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
            }
        }

        @JavascriptInterface
        fun togglePause(paused: Boolean) {
            mainHandler.post {
                engine.setPaused(paused)
                if (paused) {
                    isLoopActive = false
                    nextAvailableTapTime = 0L
                    mainHandler.removeCallbacks(frameLoop)
                    mainHandler.removeCallbacksAndMessages(tapToken)
                    evalJs("updateBestiaryStatus('Bot Pausado')")
                } else if (isAnyFeatureActive()) {
                    isLoopActive = false
                    ensureLoopRunning(forceRestart = true)
                }
            }
        }

        @JavascriptInterface
        fun startPointCalibration(pointName: String) {
            openCalibrationOverlay(pointName)
        }

        @JavascriptInterface
        fun pickWaypoint() {
            captureMinimapWaypoint()
        }

        @JavascriptInterface
        fun captureMinimapWaypoint() {
            mainHandler.post {
                isCalibrating = true
                isLoopActive = false
                mainHandler.removeCallbacks(frameLoop)
                mainHandler.removeCallbacksAndMessages(tapToken)
                evalJs("updateBestiaryStatus('Salvando posição atual...')")
                captureMinimapWaypointWithRetry(1)
            }
        }

        @JavascriptInterface
        fun setHudFocusable(focusable: Boolean) {
            mainHandler.post {
                val params = hudParams ?: return@post
                val view = hudWebView ?: return@post
                params.flags = if (focusable) {
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                } else {
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                }
                runCatching { windowManager.updateViewLayout(view, params) }
            }
        }

        @JavascriptInterface
        fun saveHunt(name: String, pointsJson: String) {
            mainHandler.post {
                runCatching {
                    val root = JSONObject(getSavedHuntsJson())
                    root.put(name, JSONArray(pointsJson))
                    saveHuntsJson(root.toString())
                    evalJs("refreshHuntsList(${JSONObject.quote(root.toString())}, ${JSONObject.quote(name)})")
                    evalJs("updateBestiaryStatus('Hunt $name salva!')")
                }
            }
        }

        @JavascriptInterface
        fun deleteHunt(name: String) {
            mainHandler.post {
                runCatching {
                    val root = JSONObject(getSavedHuntsJson())
                    root.remove(name)
                    saveHuntsJson(root.toString())
                    evalJs("refreshHuntsList(${JSONObject.quote(root.toString())}, '')")
                    evalJs("updateBestiaryStatus('Hunt removida')")
                }
            }
        }

        @JavascriptInterface
        fun requestHuntsList() {
            mainHandler.post {
                val json = getSavedHuntsJson()
                evalJs("refreshHuntsList(${JSONObject.quote(json)}, '')")
            }
        }

        @JavascriptInterface
        fun toggleWaypoints(enabled: Boolean, wpsJson: String) {
            mainHandler.post {
                if (enabled) {
                    val list = mutableListOf<BestiaryEngine.MinimapWaypoint>()
                    runCatching {
                        val arr = JSONArray(wpsJson)
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val label = obj.optString("label", "WP #${i + 1}")
                            val tplStr = obj.optString("tpl", "")
                            if (tplStr.isNotEmpty()) {
                                val parts = tplStr.split(",")
                                if (parts.size == 100) {
                                    val tplArr = IntArray(100) { idx -> parts[idx].toInt() }
                                    list.add(BestiaryEngine.MinimapWaypoint(label, tplArr))
                                }
                            }
                        }
                    }
                    autoUnpauseIfNeeded()
                    engine.loadMinimapWaypoints(list)
                    engine.setWaypointsEnabled(true)
                    if (engine.isWaypointsEnabled) ensureLoopRunning(forceRestart = true)
                } else {
                    engine.setWaypointsEnabled(false)
                    stopLoopIfIdle()
                }
            }
        }
    }
}
