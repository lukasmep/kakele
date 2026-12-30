package com.aetherbot.kakele

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.text.InputType
import java.io.File
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.accessibility.AccessibilityEvent
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.hypot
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
    private var hudRoot: FrameLayout? = null
    private var hudCard: LinearLayout? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var calibrationView: View? = null
    private var mapGuideView: View? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var workerExecutor = Executors.newSingleThreadExecutor()
    private val isProcessingFrame = AtomicBoolean(false)
    @Volatile
    private var frameLockStartedAt = 0L
    @Volatile
    private var workerExecStartedAt = 0L
    @Volatile
    private var lastFrameDoneAt = 0L
    private val tapToken = Any()

    @Volatile
    private var isCalibrating = false
    @Volatile
    private var isRecordingRoute = false
    private var lastRecOdomGrid: IntArray? = null
    private var recPosX = 0f
    private var recPosY = 0f
    private var lastSavedRecX = 0f
    private var lastSavedRecY = 0f
    private var lastSavedRecZ = -1
    private var lastSavedFull12: IntArray? = null
    private var lastRecFull12: IntArray? = null
    private var prevRecDirX = 0f
    private var prevRecDirY = 0f
    private var hasPrevRecDir = false
    private var recordLoopIntervalMs = 260L
    // Migalhas de pão: toda posição nova lida durante a gravação (x, y, z). A rota final é reconstruída a partir delas.
    private val recCrumbs: MutableList<FloatArray> = java.util.Collections.synchronizedList(mutableListOf<FloatArray>())
    private var isLoopActive = false
    @Volatile
    private var nextAvailableTapTime = 0L
    private var captureIntervalMs = 260L
    private var fishingCaptureIntervalMs = 110L
    private var fishingOkStreak = 0
    private var waypointCaptureIntervalMs = 200L
    private var waypointOkStreak = 0
    private var combatCaptureIntervalMs = 190L
    private var combatOkStreak = 0
    private var mpNullStreak = 0

    private var isMinimized = false
    private var isTranslucent = false
    private var expandedHeightPx = 0

    // Estado da UI Nativa (Dock Lateral)
    private var currentGoal = 10
    private var currentTab = "atk"
    private var savedHunts = JSONObject()

    // Aba Magia (v119): 5 Magias + 4 Defesas com nome real do Kakele (editável), temporizador e gatilho por mobs
    private data class SpellSlot(
        val key: String,
        val defaultLabel: String,
        var label: String,
        val isDef: Boolean,
        var enabled: Boolean = false,
        var intervalSec: Int = 30,
        var minMobs: Int = 0, // 0 = sempre no tempo | 2+/3+/4+/5+ = só dispara com X+ mobs na tela
        var point: PointF = PointF(0f, 0f),
        var lastCastTime: Long = 0L,
        var inPreset: Boolean = false // v126: lembra se faz parte do seu kit para Ligar/Desligar Todas de uma vez!
    )

    private val spellSlots = listOf(
        SpellSlot("magia_1", "Peq. Adrenalina", "Peq. Adrenalina", false, false, 175),
        SpellSlot("magia_2", "Fúria Leve", "Fúria Leve", false, false, 175),
        SpellSlot("magia_3", "Sanguessuga", "Sanguessuga", false, false, 175),
        SpellSlot("magia_4", "Enfurecer Peq.", "Enfurecer Peq.", false, false, 2, 3),
        SpellSlot("magia_5", "Aceleração", "Aceleração", false, false, 24),
        SpellSlot("mdef_1", "Defesa 1", "Defesa 1", true, false, 30),
        SpellSlot("mdef_2", "Defesa 2", "Defesa 2", true, false, 60),
        SpellSlot("mdef_3", "Defesa 3", "Defesa 3", true, false, 120),
        SpellSlot("mdef_4", "Defesa 4", "Defesa 4", true, false, 180)
    )
    private var selectedSpellKey = "magia_4"
    private val spellSubTabBtns = linkedMapOf<String, TextView>()
    private val spellMobBtns = linkedMapOf<Int, TextView>()
    private var spellTitleTv: TextView? = null
    private var spellNameEdit: EditText? = null
    private var spellToggleBtn: TextView? = null
    private var spellMasterAllBtn: TextView? = null
    private var spellCalibBtn: TextView? = null
    private var spellTimerEdit: EditText? = null
    private var masterSetupBtn: TextView? = null
    private var ignoreMobEdit: EditText? = null
    private var ignoreMobInfoTv: TextView? = null
    private var ignoredCreaturesRaw: String = ""

    private fun resolveSpellTapPoint(slot: SpellSlot, frame: Bitmap): PointF? {
        if (slot.point.x > 0f && slot.point.y > 0f) return slot.point
        // v95: se for a Magia 4 (roxa) e ainda não estiver calibrada, usa a posição fixa detectada no vídeo
        if (slot.key == "magia_4") {
            return PointF(frame.width * 0.885f, frame.height * 0.736f)
        }
        return null
    }

    private fun hasAnyCustomSpellEnabled(): Boolean =
        spellSlots.any { it.enabled && ((it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4") }

    private fun processCustomSpells(frame: Bitmap, now: Long, monsterCount: Int): Boolean {
        if (isCalibrating || isRecordingRoute) return false

        // v136: PRIORIDADE DE COMBATE! Se há mobs colados e uma magia de ataque (ex.: Enfurecer) está pronta,
        // dispara ela IMEDIATAMENTE sem esperar os 3 buffs de 3 minutos (evita quase morrer cercado de mobs!).
        for (slot in spellSlots) {
            if (!slot.enabled || slot.minMobs <= 0) continue
            val pt = resolveSpellTapPoint(slot, frame) ?: continue
            if (engine.isPointCoveredByOpenMapa(pt.x, pt.y, now)) continue
            val intervalMs = slot.intervalSec.coerceAtLeast(1) * 1000L
            val isPurpleSlot = slot.key == "magia_4"
            val elapsed = if (slot.lastCastTime == 0L) Long.MAX_VALUE else (now - slot.lastCastTime)
            val visualFastReady = isPurpleSlot && elapsed >= 1000L && engine.isPurpleSpellReady(frame, pt)
            val timerReady = if (isPurpleSlot) {
                visualFastReady || (elapsed >= intervalMs.coerceAtLeast(1800L))
            } else {
                elapsed >= intervalMs
            }
            val mobReady = monsterCount >= slot.minMobs
            if (timerReady && mobReady && engine.canCastMobSpell(now)) {
                slot.lastCastTime = now
                engine.castExternalUiSpell(now, pt.x, pt.y)
                val modeTag = if (visualFastReady && elapsed < intervalMs) "pronta" else "${slot.intervalSec}s"
                setStatusText("✨ ${slot.label} ($monsterCount mobs) ativada ($modeTag)")
                return true
            }
        }

        // Nos intervalos entre um Enfurecer e outro (ou quando não há mobs), renova os buffs de tempo rapidamente!
        for (slot in spellSlots) {
            if (!slot.enabled || slot.minMobs > 0) continue
            if (engine.isComboAtkEnabled && (slot.key == "magia_1" || slot.key == "magia_2" || slot.key == "magia_3")) continue
            if (engine.isAutoHurEnabled && slot.key == "magia_5") continue
            val pt = resolveSpellTapPoint(slot, frame) ?: continue
            val intervalMs = slot.intervalSec.coerceAtLeast(1) * 1000L
            val elapsed = if (slot.lastCastTime == 0L) Long.MAX_VALUE else (now - slot.lastCastTime)
            if (elapsed >= intervalMs && engine.canCastGlobalSpell(now)) {
                val safePt = if (slot.key == "magia_5") engine.safeHurTapPoint(frame, pt) else pt
                if (engine.isPointCoveredByOpenMapa(safePt.x, safePt.y, now)) continue
                slot.lastCastTime = now
                engine.castExternalUiSpell(now, safePt.x, safePt.y)
                setStatusText("✨ ${slot.label} renovada (${slot.intervalSec}s)")
                return true
            }
        }
        return false
    }

    private fun syncCustomSpellsToEngine() {
        val active = hasAnyCustomSpellEnabled()
        engine.hasMobSpellEnabled = spellSlots.any {
            it.enabled && it.minMobs > 0 && ((it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4")
        }
        engine.onProcessCustomSpells = if (!active) {
            null
        } else { frame, now, monsterCount ->
            processCustomSpells(frame, now, monsterCount)
        }
    }

    private fun saveSpellSlot(slot: SpellSlot) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString("spell_${slot.key}_name", slot.label)
            .putBoolean("spell_${slot.key}_en", slot.enabled)
            .putBoolean("spell_${slot.key}_preset", slot.inPreset)
            .putInt("spell_${slot.key}_sec", slot.intervalSec)
            .putInt("spell_${slot.key}_mobs", slot.minMobs)
            .putFloat("spell_${slot.key}_x", slot.point.x)
            .putFloat("spell_${slot.key}_y", slot.point.y)
            .apply()
        if (slot.key == "magia_5") {
            engine.hurDurationMs = slot.intervalSec.coerceIn(5, 300) * 1000L
        }
    }
    private val draftWaypoints = mutableListOf<JSONObject>()
    private var wpReverse = false   // Loop inverso (N→1→N)
    private var suppressSpinnerEvent = false
    private var lastSelectedSpinnerPos = -1

    // Referências das views nativas do HUD
    private var bodyWrapView: LinearLayout? = null
    private var headerBarView: LinearLayout? = null
    private var minBtnView: TextView? = null
    private var recMiniBtn: TextView? = null
    private var hurMiniBtn: TextView? = null
    private var atksMiniBtn: TextView? = null
    private var pauseMiniBtn: TextView? = null
    private var hurMainBtn: TextView? = null
    private var antiParalyzeBtn: TextView? = null
    private var atksMainBtn: TextView? = null
    private var autoAtkBtn: TextView? = null
    private var comboAtkBtn: TextView? = null
    private var lastComboText = "OFF"
    private var pauseMainBtn: TextView? = null
    private var bestiaryCheck: CheckBox? = null
    private var goalValTv: TextView? = null
    private var progressTv: TextView? = null
    private var spellsStatusTv: TextView? = null
    private var statusFooterTv: TextView? = null

    // Aba Heal
    private var vitalHpTv: TextView? = null
    private var vitalMpTv: TextView? = null
    private var healSpellCheck: CheckBox? = null
    private var hpPotCheck: CheckBox? = null
    private var mpPotCheck: CheckBox? = null
    private var lowHpAlertCheck: CheckBox? = null
    private var healSpellValTv: TextView? = null
    private var hpPotValTv: TextView? = null
    private var mpPotValTv: TextView? = null
    private var lowHpValTv: TextView? = null

    // Aba Cave
    private var huntSpinner: Spinner? = null
    private var huntNameEdit: EditText? = null
    private var recordRouteBtn: TextView? = null
    private var captureWpBtn: TextView? = null
    private var wpPreviewTv: TextView? = null
    private var wpToggleBtn: TextView? = null
    private var wpStartInfoTv: TextView? = null
    private var wpStartIndex: Int = 0
    private var wpStartDir: Int = 1
    private var wpStartManual: Boolean = false
    private var fishingToggleBtn: TextView? = null
    private var fishingWaterBtn: TextView? = null
    private var pasteJsonBox: LinearLayout? = null
    private var pasteJsonEdit: EditText? = null
    private var telemetryBox: LinearLayout? = null
    private var telemetrySummaryTv: TextView? = null
    private var wpModeBtn: TextView? = null
    private var mapGuideBtn: TextView? = null

    // Abas e Botões de Calibração
    private val tabButtons = mutableMapOf<String, LinearLayout>()
    private val tabPanels = mutableMapOf<String, View>()
    private val calibButtons = mutableMapOf<String, TextView>()
    private val calibBaseLabels = linkedMapOf(
        "chaseBtn" to "Botão Perseguir",
        "attackBtn" to "Botão Ataque (Espada)",
        "hurBtn" to "Botão Hur",
        "atkSBtn" to "Botão AtkS",
        "comboAtkSpeedBtn" to "Combo: Peq. Adrenalina (AS)",
        "comboDmgBtn" to "Combo: Fúria Leve (Dano)",
        "comboLeechBtn" to "Combo: Sanguessuga de Saúde",
        "healSpellBtn" to "Botão Cura (Magia)",
        "hpPotBtn" to "Botão Poção HP",
        "mpPotBtn" to "Botão Poção MP",
        "touchpadCenter" to "Centro Touchpad",
        "minimapCenter" to "Centro Minimapa"
    )

    private var lastHurText = "OFF"
    private var lastAtkSText = "OFF"

    private val engine: BestiaryEngine by lazy {
        BestiaryEngine(
            onTap = { x, y, durationMs -> performTap(x, y, durationMs) },
            onKillCountUpdated = { current, goal ->
                mainHandler.post { progressTv?.text = "$current / $goal" }
            },
            onGoalReached = {
                mainHandler.post {
                    setStatusText("Meta concluída!")
                    bestiaryCheck?.isChecked = false
                    playAlertBeep()
                    stopLoopIfIdle()
                }
            },
            onStatusChanged = { status ->
                mainHandler.post { setStatusText(status) }
            },
            onHurStatusChanged = { status ->
                mainHandler.post {
                    lastHurText = status
                    spellsStatusTv?.text = "Hur $lastHurText · AtkS $lastAtkSText"
                }
            },
            onAtkSStatusChanged = { status ->
                mainHandler.post {
                    lastAtkSText = status
                    spellsStatusTv?.text = "Hur $lastHurText · AtkS $lastAtkSText"
                }
            },
            onTaskKill = { _ -> },
            onVitalsUpdated = { hpPct, mpPct ->
                mainHandler.post {
                    vitalHpTv?.text = if (hpPct >= 0) "$hpPct%" else "--%"
                    vitalMpTv?.text = if (mpPct >= 0) "$mpPct%" else "--%"
                }
            },
            onLowHpAlert = {
                mainHandler.post {
                    playAlertBeep()
                    setStatusText("ALERTA: HP CRÍTICO!")
                }
            },
            onButtonRelocated = { key, x, y ->
                saveCalibration(key, PointF(x, y))
                mainHandler.post {
                    setStatusText("$key achado em (${x.toInt()},${y.toInt()})!")
                }
            },
            onDrag = { x1, y1, x2, y2, durationMs -> performDrag(x1, y1, x2, y2, durationMs) }
        )
    }

    private val frameLoop: Runnable = object : Runnable {
        override fun run() {
            if (!isLoopActive || isCalibrating || isRecordingRoute || engine.isPaused || !isAnyFeatureActive()) return
            captureAndProcess()
        }
    }

    private val recordLoop: Runnable = object : Runnable {
        override fun run() {
            if (!isRecordingRoute || isCalibrating) return
            captureRouteTick()
        }
    }

    // v123: Watchdog anti-travamento (Android 14/15 & HyperOS):
    // Se takeScreenshot() perder callback ou travar por > 4.5s (ou nenhum frame completar em > 6s),
    // destrava automaticamente isProcessingFrame e reinicia o loop sem precisar fechar o bot!
    private val loopWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (!isLoopActive || isCalibrating || isRecordingRoute || engine.isPaused || !isAnyFeatureActive()) {
                return
            }
            val now = System.currentTimeMillis()
            val lockedTooLong = isProcessingFrame.get() && frameLockStartedAt > 0L && (now - frameLockStartedAt) > 4500L
            val idleTooLong = lastFrameDoneAt > 0L && (now - lastFrameDoneAt) > 6000L
            val workerHung = workerExecStartedAt > 0L && (now - workerExecStartedAt) > 9000L

            if (lockedTooLong || idleTooLong || workerHung) {
                if (workerHung) {
                    runCatching { workerExecutor.shutdownNow() }
                    workerExecutor = Executors.newSingleThreadExecutor()
                    workerExecStartedAt = 0L
                }
                isProcessingFrame.set(false)
                frameLockStartedAt = 0L
                nextAvailableTapTime = 0L
                lastFrameDoneAt = now
                mainHandler.removeCallbacks(frameLoop)
                mainHandler.post(frameLoop)
            }
            mainHandler.postDelayed(this, 3000L)
        }
    }

    private fun isAnyFeatureActive(): Boolean {
        return !engine.isPaused && (
            engine.isRunning ||
                engine.isAutoHurEnabled ||
                engine.isAntiParalyzeEnabled ||
                engine.isAutoAtkSEnabled ||
                engine.isComboAtkEnabled ||
                engine.isAutoAtkEnabled ||
                engine.isWaypointsEnabled ||
                engine.isFishingEnabled ||
                engine.isHealingActive() ||
                hasAnyCustomSpellEnabled()
            )
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        OpenCvVision.init()
        loadSavedSettings()
        engine.onComboStatusChanged = { txt ->
            mainHandler.post {
                lastComboText = txt
                if (engine.isComboAtkEnabled) {
                    comboAtkBtn?.text = "⚡ Combo Ataque: $txt"
                }
            }
        }
        engine.setPaused(true)
        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        showHudSafe()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            val view = hudRoot ?: return@post
            val params = hudParams ?: return@post
            val dm = resources.displayMetrics
            params.width = params.width.coerceIn(dp(230), (dm.widthPixels * 0.92f).toInt().coerceAtLeast(dp(230)))
            if (!isMinimized) {
                params.height = params.height.coerceIn(dp(140), (dm.heightPixels * 0.90f).toInt().coerceAtLeast(dp(140)))
                expandedHeightPx = params.height
            }
            val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
            val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
            params.x = params.x.coerceIn(0, maxX)
            params.y = params.y.coerceIn(0, maxY)
            runCatching { windowManager.updateViewLayout(view, params) }
            ensureHudClearOfVitals()
            syncHudBoundsToEngine()
        }
    }

    override fun onInterrupt() {
        // v123: NÃO chama stopAllInternal() aqui! No Xiaomi HyperOS, interrupções passageiras do sistema
        // disparavam onInterrupt() e desligavam todas as funções do bot por baixo dos panos mantendo o HUD "ON"!
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        runCatching { workerExecutor.shutdownNow() }
        stopAllInternal()
        hideHudSafe()
        calibrationView?.let { runCatching { windowManager.removeView(it) } }
        calibrationView = null
        removeMapGuideOverlay()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun makeBg(
        fillColor: Int,
        radiusDp: Int = 6,
        strokeColor: Int = 0,
        strokeWidthDp: Int = 1
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) {
                setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
            }
        }
    }

    private fun setStatusText(msg: String) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            statusFooterTv?.text = msg
        } else {
            mainHandler.post { statusFooterTv?.text = msg }
        }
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
            return PointF(prefs.getFloat("${name}_x", 0f), prefs.getFloat("${name}_y", 0f))
        }
        engine.hurButton = readPoint("hurBtn")
        engine.atkSButton = readPoint("atkSBtn")
        engine.comboAtkSpeedButton = readPoint("comboAtkSpeedBtn")
        engine.comboDmgButton = readPoint("comboDmgBtn")
        engine.comboLeechButton = readPoint("comboLeechBtn")
        engine.chaseButton = readPoint("chaseBtn")
        engine.attackButton = readPoint("attackBtn")
        engine.healSpellButton = readPoint("healSpellBtn")
        engine.hpPotButton = readPoint("hpPotBtn")
        engine.mpPotButton = readPoint("mpPotBtn")
        engine.touchpadCenter = readPoint("touchpadCenter")
        engine.minimapCenter = readPoint("minimapCenter")
        engine.fishingWaterPoint = readPoint("fishingWater")

        engine.healSpellThreshold = prefs.getInt("heal_spell_thr", 75)
        engine.hpPotThreshold = prefs.getInt("hp_pot_thr", 50)
        engine.mpPotThreshold = prefs.getInt("mp_pot_thr", 45)
        engine.lowHpAlertThreshold = prefs.getInt("low_hp_alert_thr", 30)
        engine.isHealSpellEnabled = prefs.getBoolean("heal_spell_on", false)
        engine.isHpPotEnabled = prefs.getBoolean("hp_pot_on", false)
        engine.isMpPotEnabled = prefs.getBoolean("mp_pot_on", false)
        engine.isLowHpAlertEnabled = prefs.getBoolean("low_hp_alert_on", false)
        engine.isAntiParalyzeEnabled = prefs.getBoolean("anti_paralyze_on", false)
        engine.waypointPingPong = prefs.getBoolean("wp_ping_pong", true)
        wpReverse = prefs.getBoolean("wp_reverse", false)

        val keys = arrayOf("hurBtn", "atkSBtn", "chaseBtn", "attackBtn", "healSpellBtn", "hpPotBtn", "mpPotBtn")
        for (k in keys) {
            val saved = prefs.getString("tpl_$k", null)
            if (!saved.isNullOrEmpty()) {
                decodeTemplate(saved)?.let { engine.setButtonTemplate(k, it) }
            }
        }

        savedHunts = runCatching {
            JSONObject(prefs.getString("saved_hunts_json", "{}") ?: "{}")
        }.getOrElse { JSONObject() }

        for (slot in spellSlots) {
            val savedName = prefs.getString("spell_${slot.key}_name", null)?.trim()
            slot.label = if (!savedName.isNullOrEmpty()) savedName else slot.defaultLabel
            slot.enabled = prefs.getBoolean("spell_${slot.key}_en", false)
            slot.inPreset = prefs.getBoolean("spell_${slot.key}_preset", slot.enabled)
            slot.intervalSec = prefs.getInt("spell_${slot.key}_sec", slot.intervalSec).coerceAtLeast(1)
            slot.minMobs = prefs.getInt("spell_${slot.key}_mobs", slot.minMobs).coerceIn(0, 8)
            slot.point = PointF(
                prefs.getFloat("spell_${slot.key}_x", 0f),
                prefs.getFloat("spell_${slot.key}_y", 0f)
            )
            slot.lastCastTime = 0L
        }
        ignoredCreaturesRaw = prefs.getString("ignored_creatures_csv", "") ?: ""
        engine.setIgnoredCreatureNamesRaw(ignoredCreaturesRaw)
        syncComboPointsFromMagiaFallback()
        syncCustomSpellsToEngine()
    }

    private fun encodeTemplate(arr: IntArray): String = arr.joinToString(",")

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

    private fun persistHunts() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString("saved_hunts_json", savedHunts.toString()).apply()
    }

    private fun stopAllInternal() {
        isRecordingRoute = false
        lastRecOdomGrid = null
        lastSavedFull12 = null
        lastRecFull12 = null
        hasPrevRecDir = false
        prevRecDirX = 0f
        prevRecDirY = 0f
        mainHandler.removeCallbacks(recordLoop)
        isLoopActive = false
        nextAvailableTapTime = 0L
        isProcessingFrame.set(false)
        frameLockStartedAt = 0L
        workerExecStartedAt = 0L
        mainHandler.removeCallbacks(frameLoop)
        mainHandler.removeCallbacks(loopWatchdog)
        mainHandler.removeCallbacksAndMessages(tapToken)
        engine.stop()
        syncCustomSpellsToEngine()
        engine.setAutoHur(false)
        engine.setAutoAtkS(false)
        engine.setComboAtk(false)
        engine.setAutoAtk(false)
        engine.setWaypointsEnabled(false)
        engine.isHealSpellEnabled = false
        engine.isHpPotEnabled = false
        engine.isMpPotEnabled = false
    }

    private fun autoUnpauseIfNeeded() {
        if (engine.isPaused) {
            engine.setPaused(false)
            syncPauseUi(false)
        }
    }

    private fun ensureLoopRunning(forceRestart: Boolean = false) {
        if (engine.isPaused || isCalibrating || isRecordingRoute) return
        val now = System.currentTimeMillis()
        if (isProcessingFrame.get() && frameLockStartedAt > 0L && (now - frameLockStartedAt) > 2500L) {
            isProcessingFrame.set(false)
            frameLockStartedAt = 0L
        }
        if (!isLoopActive || forceRestart) {
            captureIntervalMs = 260L
            lastFrameDoneAt = now
            isLoopActive = true
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.removeCallbacks(loopWatchdog)
            mainHandler.post(frameLoop)
            mainHandler.postDelayed(loopWatchdog, 3000L)
        }
    }

    private fun stopLoopIfIdle() {
        if (!isAnyFeatureActive()) {
            isLoopActive = false
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.removeCallbacks(loopWatchdog)
        }
    }

    private fun setHudFocusable(focusable: Boolean) {
        val params = hudParams ?: return
        val view = hudRoot ?: return
        params.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    private fun showHudSafe() {
        mainHandler.post {
            if (!Settings.canDrawOverlays(this)) return@post
            if (hudRoot != null) return@post
            showNativeHud()
        }
    }

    private fun hideHudSafe() {
        mainHandler.post {
            stopAllInternal()
            hudRoot?.let { runCatching { windowManager.removeView(it) } }
            hudRoot = null
            hudCard = null
            hudParams = null
            isMinimized = false
            removeMapGuideOverlay()
            engine.setHudRect(0f, 0f, 0f, 0f)
        }
    }

    private fun syncHudBoundsToEngine() {
        val p = hudParams
        val root = hudRoot
        if (p == null || root == null) {
            engine.setHudRect(0f, 0f, 0f, 0f)
            return
        }
        // v120: Margem segura de 14dp e uso imediato do maior tamanho entre root e LayoutParams
        // (evita que o corpo do HUD aberto fique fora da área de exclusão enquanto o WindowManager termina o layout!)
        val pad = dp(14).toFloat()
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val hasLoc = root.isAttachedToWindow && (loc[0] > 0 || loc[1] > 0)
        val left = if (hasLoc) loc[0].toFloat() else p.x.toFloat()
        val top = if (hasLoc) loc[1].toFloat() else p.y.toFloat()
        val pw = if (p.width > 0) p.width.toFloat() else 0f
        val ph = if (p.height > 0) p.height.toFloat() else 0f
        val rw = if (root.width > 0) root.width.toFloat() else 0f
        val rh = if (root.height > 0) root.height.toFloat() else 0f
        val w = maxOf(pw, rw)
        val h = if (isMinimized) {
            if (ph > 0f) ph else rh
        } else {
            maxOf(ph, rh)
        }
        engine.setHudRect(
            (left - pad).coerceAtLeast(0f),
            (top - pad).coerceAtLeast(0f),
            left + w + pad,
            top + h + pad
        )
    }

    /**
     * v127: Garante que o HUD nunca fique tampando as barras de HP/MP (canto superior esquerdo)
     * ao girar o celular para o jogo (paisagem), minimizar ou ativar Poção HP/MP/Cura!
     */
    private fun ensureHudClearOfVitals() {
        val view = hudRoot ?: return
        val params = hudParams ?: return
        val dm = resources.displayMetrics
        if (dm.widthPixels <= dm.heightPixels) return // só ajusta em paisagem (jogo aberto)
        val safeLeft = (dm.widthPixels * 0.29f).toInt()
        val vitalsBottom = (dm.heightPixels * 0.125f).toInt()
        if (params.x < safeLeft && params.y < vitalsBottom) {
            val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
            params.x = safeLeft.coerceAtMost(maxX)
            runCatching { windowManager.updateViewLayout(view, params) }
            syncHudBoundsToEngine()
        }
    }

    // =========================================================================
    // CONSTRUÇÃO DO HUD 100% NATIVO (DOCK LATERAL — NUNCA TRAVA NO HYPEROS!)
    // =========================================================================

    @SuppressLint("ClickableViewAccessibility")
    private fun showNativeHud() {
        val ctx = this
        val root = FrameLayout(ctx)

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = makeBg(
                fillColor = Color.argb(240, 15, 20, 32),
                radiusDp = 10,
                strokeColor = Color.argb(120, 56, 189, 248),
                strokeWidthDp = 2
            )
            clipToOutline = true
        }
        hudCard = card
        root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // 1) HEADER (Arraste + Atalhos Rápidos)
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(4), dp(6), dp(4))
            setBackgroundColor(Color.argb(245, 24, 34, 52))
        }
        headerBarView = header

        val dragTitle = TextView(ctx).apply {
            text = "⠿ v145"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        // Arraste suave no título
        var dragStartX = 0f
        var dragStartY = 0f
        var winStartX = 0
        var winStartY = 0
        dragTitle.setOnTouchListener { _, event ->
            val params = hudParams ?: return@setOnTouchListener false
            val v = hudRoot ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    dragStartX = event.rawX
                    dragStartY = event.rawY
                    winStartX = params.x
                    winStartY = params.y
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm = resources.displayMetrics
                    val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
                    params.x = (winStartX + (event.rawX - dragStartX).toInt()).coerceIn(0, maxX)
                    params.y = (winStartY + (event.rawY - dragStartY).toInt()).coerceIn(0, maxY)
                    runCatching { windowManager.updateViewLayout(v, params) }
                    syncHudBoundsToEngine()
                    true
                }
                else -> false
            }
        }
        header.addView(dragTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun makeHeaderPill(label: String, bgHex: String = "#334155", onClick: () -> Unit): TextView {
            return TextView(ctx).apply {
                text = label
                textSize = 10f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E2E8F0"))
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(3), dp(6), dp(3))
                background = makeBg(Color.parseColor(bgHex), 5, Color.argb(70, 148, 163, 184), 1)
                setOnClickListener { onClick() }
            }
        }

        val pillLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(3)
        }
        recMiniBtn = makeHeaderPill("⏹ 0", "#DC2626") { stopRouteRecording(autoSave = true) }.apply {
            visibility = View.GONE
        }
        hurMiniBtn = makeHeaderPill("Hur") { toggleHurAction() }
        atksMiniBtn = makeHeaderPill("AtkS") { toggleAtkSAction() }
        pauseMiniBtn = makeHeaderPill("⏸") { togglePauseAction() }
        val opacityBtn = makeHeaderPill("◐") { toggleOpacityAction() }
        minBtnView = makeHeaderPill("—") { toggleMinimizeAction() }
        val closeBtn = makeHeaderPill("✕", "#991B1B") { hideHudSafe() }

        header.addView(recMiniBtn, pillLp)
        header.addView(hurMiniBtn, pillLp)
        header.addView(atksMiniBtn, pillLp)
        header.addView(pauseMiniBtn, pillLp)
        header.addView(opacityBtn, pillLp)
        header.addView(minBtnView, pillLp)
        header.addView(closeBtn, pillLp)

        card.addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))

        // Linha divisória
        val headerDivider = View(ctx).apply { setBackgroundColor(Color.argb(55, 148, 163, 184)) }
        card.addView(headerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        // 2) CORPO DOCK LATERAL (Barra Vertical Esquerda + Conteúdo à Direita)
        val bodyWrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        bodyWrapView = bodyWrap

        val dockRail = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(5), dp(4), dp(5))
            setBackgroundColor(Color.argb(220, 10, 14, 24))
        }

        tabButtons.clear()
        val tabsSpec = listOf(
            Triple("atk", "⚔️", "Atk"),
            Triple("magia", "✨", "Magia"),
            Triple("heal", "❤️", "Heal"),
            Triple("cave", "🗺️", "Cave"),
            Triple("calib", "🎯", "Calib")
        )
        for ((key, ico, label) in tabsSpec) {
            val btn = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(2), dp(5), dp(2), dp(5))
                setOnClickListener { switchTab(key) }
            }
            val icoTv = TextView(ctx).apply {
                text = ico
                textSize = 12f
                gravity = Gravity.CENTER
            }
            val lblTv = TextView(ctx).apply {
                text = label
                textSize = 9f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#94A3B8"))
                gravity = Gravity.CENTER
            }
            btn.addView(icoTv)
            btn.addView(lblTv)
            tabButtons[key] = btn
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(3)
            }
            dockRail.addView(btn, lp)
        }
        bodyWrap.addView(dockRail, LinearLayout.LayoutParams(dp(46), ViewGroup.LayoutParams.MATCH_PARENT))

        val railDivider = View(ctx).apply { setBackgroundColor(Color.argb(50, 148, 163, 184)) }
        bodyWrap.addView(railDivider, LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT))

        // Área de conteúdo à direita + rodapé de status
        val contentCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
        }
        val panelsHost = FrameLayout(ctx).apply {
            setPadding(dp(7), dp(7), dp(7), dp(14))
        }

        tabPanels.clear()
        tabPanels["atk"] = buildAtkPanel(ctx)
        tabPanels["magia"] = buildMagiaPanel(ctx)
        tabPanels["heal"] = buildHealPanel(ctx)
        tabPanels["cave"] = buildCavePanel(ctx)
        tabPanels["calib"] = buildCalibPanel(ctx)

        for ((_, panelView) in tabPanels) {
            panelsHost.addView(panelView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        scroll.addView(panelsHost, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentCol.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Rodapé de status fixo
        val footerDivider = View(ctx).apply { setBackgroundColor(Color.argb(50, 148, 163, 184)) }
        contentCol.addView(footerDivider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)))

        val footerTv = TextView(ctx).apply {
            text = "Pronto"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            setBackgroundColor(Color.argb(230, 15, 23, 42))
            setPadding(dp(7), dp(4), dp(22), dp(4))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusFooterTv = footerTv
        contentCol.addView(footerTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        bodyWrap.addView(contentCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        card.addView(bodyWrap, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 3) ALÇA DE REDIMENSIONAMENTO (◢ canto inferior direito)
        val resizeHandle = TextView(ctx).apply {
            text = "◢"
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.BOTTOM or Gravity.END
            setPadding(dp(4), dp(4), dp(3), dp(2))
        }
        var resStartX = 0f
        var resStartY = 0f
        var resStartW = 0
        var resStartH = 0
        resizeHandle.setOnTouchListener { _, event ->
            val params = hudParams ?: return@setOnTouchListener false
            val v = hudRoot ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    resStartX = event.rawX
                    resStartY = event.rawY
                    resStartW = params.width
                    resStartH = params.height
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dm = resources.displayMetrics
                    val minW = dp(230)
                    val maxW = (dm.widthPixels * 0.90f).toInt().coerceAtLeast(minW)
                    params.width = (resStartW + (event.rawX - resStartX).toInt()).coerceIn(minW, maxW)
                    if (!isMinimized) {
                        val minH = dp(150)
                        val maxH = (dm.heightPixels * 0.90f).toInt().coerceAtLeast(minH)
                        params.height = (resStartH + (event.rawY - resStartY).toInt()).coerceIn(minH, maxH)
                        expandedHeightPx = params.height
                    }
                    val maxX = (dm.widthPixels - params.width).coerceAtLeast(0)
                    val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
                    params.x = params.x.coerceIn(0, maxX)
                    params.y = params.y.coerceIn(0, maxY)
                    runCatching { windowManager.updateViewLayout(v, params) }
                    syncHudBoundsToEngine()
                    true
                }
                else -> false
            }
        }
        root.addView(
            resizeHandle,
            FrameLayout.LayoutParams(dp(26), dp(26), Gravity.BOTTOM or Gravity.END)
        )

        val dm = resources.displayMetrics
        val initW = dp(285).coerceAtMost((dm.widthPixels * 0.58f).toInt())
        val initH = dp(268).coerceAtMost((dm.heightPixels * 0.78f).toInt())
        expandedHeightPx = initH
        val startX = (dm.widthPixels * 0.29f).toInt().coerceAtMost((dm.widthPixels - initW).coerceAtLeast(0))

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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        hudRoot = root
        hudParams = params
        windowManager.addView(root, params)
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncHudBoundsToEngine() }
        syncHudBoundsToEngine()
        root.post { syncHudBoundsToEngine() }

        switchTab("atk")
        refreshCalibButtonsUi()
        refreshHuntsSpinner("")
    }

    private fun makeActionBtn(ctx: Context, label: String, bgHex: String = "#1E293B", onClick: () -> Unit): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(7), dp(6), dp(7))
            background = makeBg(Color.parseColor(bgHex), 6, Color.argb(80, 148, 163, 184), 1)
            setOnClickListener { onClick() }
        }
    }

    private fun makeStepBtn(ctx: Context, label: String, onClick: () -> Unit): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = makeBg(Color.parseColor("#334155"), 4, Color.argb(70, 148, 163, 184), 1)
            setOnClickListener { onClick() }
        }
    }

    private fun buildAtkPanel(ctx: Context): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // v126: Botão Mestre para ligar/desligar TODAS as configurações salvas de uma vez + salvar setup atual
        val setupRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        masterSetupBtn = makeActionBtn(ctx, "⚡ Ligar Meu Setup", "#0F766E") { toggleMasterSetupAction() }
        val saveSetupBtn = makeActionBtn(ctx, "💾", "#1E3A8A") { saveCurrentSetupPresetAction() }
        setupRow.addView(masterSetupBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        setupRow.addView(saveSetupBtn, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(setupRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        val spellRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        hurMainBtn = makeActionBtn(ctx, "Hur: OFF") { toggleHurAction() }
        atksMainBtn = makeActionBtn(ctx, "AtkS: OFF") { toggleAtkSAction() }
        spellRow.addView(hurMainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        spellRow.addView(atksMainBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(spellRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        antiParalyzeBtn = makeActionBtn(
            ctx,
            if (engine.isAntiParalyzeEnabled) "⚡ Anti-Paralyze: ON" else "⚡ Anti-Paralyze: OFF",
            if (engine.isAntiParalyzeEnabled) "#0284C7" else "#1E293B"
        ) { toggleAntiParalyzeAction() }
        col.addView(
            antiParalyzeBtn,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
        )

        autoAtkBtn = makeActionBtn(ctx, "⚔ Auto Atk: OFF") { toggleAutoAtkAction() }
        col.addView(autoAtkBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        comboAtkBtn = makeActionBtn(ctx, "⚡ Combo Ataque: OFF") { toggleComboAtkAction() }
        col.addView(comboAtkBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        pauseMainBtn = makeActionBtn(ctx, "⏸ Pausar Bot") { togglePauseAction() }
        col.addView(pauseMainBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        // v126: Lista de Criaturas Ignoradas no Auto Ataque (ex.: Porco, Pombo)
        val ignCard = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = makeBg(Color.argb(200, 30, 41, 59), 7, Color.argb(75, 248, 113, 113), 1)
        }
        val ignTitle = TextView(ctx).apply {
            text = "🚫 IGNORAR NO AUTO ATK (vírgula):"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FCA5A5"))
        }
        ignCard.addView(ignTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(3) })
        val ignRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val ignEdit = EditText(ctx).apply {
            hint = "Ex: Porco, Pombo"
            setText(ignoredCreaturesRaw)
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 10f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = makeBg(Color.argb(230, 15, 23, 42), 5, Color.argb(80, 148, 163, 184), 1)
            setOnFocusChangeListener { _, hasFocus -> setHudFocusable(hasFocus) }
            setOnClickListener { setHudFocusable(true); requestFocus() }
        }
        ignoreMobEdit = ignEdit
        val ignSaveBtn = makeActionBtn(ctx, "✓", "#15803D") {
            val raw = ignoreMobEdit?.text?.toString()?.trim().orEmpty()
            applyIgnoredCreaturesRaw(raw, savePrefs = true)
            setHudFocusable(false)
            ignoreMobEdit?.clearFocus()
            setStatusText(if (raw.isEmpty()) "Lista de ignorados limpa!" else "🚫 Ignorando: $raw")
        }
        ignRow.addView(ignEdit, LinearLayout.LayoutParams(0, dp(29), 1f).apply { marginEnd = dp(4) })
        ignRow.addView(ignSaveBtn, LinearLayout.LayoutParams(dp(34), dp(29)))
        ignCard.addView(ignRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
        val ignInfo = TextView(ctx).apply {
            textSize = 9f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        ignoreMobInfoTv = ignInfo
        ignCard.addView(ignInfo)
        refreshIgnoredCreaturesUi()
        col.addView(ignCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        // Card Bestiário: Porco
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(7), dp(6), dp(7), dp(6))
            background = makeBg(Color.argb(185, 30, 41, 59), 7, Color.argb(50, 148, 163, 184), 1)
        }
        val row1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titleTv = TextView(ctx).apply {
            text = "Bestiário: Porco"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        bestiaryCheck = CheckBox(ctx).apply {
            setOnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    autoUnpauseIfNeeded()
                    engine.start(currentGoal)
                    ensureLoopRunning(forceRestart = true)
                } else {
                    engine.stop()
                    stopLoopIfIdle()
                }
            }
        }
        row1.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(bestiaryCheck)
        card.addView(row1)

        val row2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val metaLbl = TextView(ctx).apply { text = "Meta:"; textSize = 11f; setTextColor(Color.parseColor("#94A3B8")) }
        goalValTv = TextView(ctx).apply {
            text = "$currentGoal"
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            minWidth = dp(30)
        }
        row2.addView(metaLbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row2.addView(makeStepBtn(ctx, "-") { changeGoal(-10) })
        row2.addView(goalValTv)
        row2.addView(makeStepBtn(ctx, "+") { changeGoal(10) })
        card.addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        val row3 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        progressTv = TextView(ctx).apply { text = "0 / $currentGoal"; textSize = 10f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD) }
        spellsStatusTv = TextView(ctx).apply { text = "Hur OFF · AtkS OFF"; textSize = 10f; setTextColor(Color.parseColor("#38BDF8")) }
        row3.addView(progressTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row3.addView(spellsStatusTv)
        card.addView(row3, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        col.addView(card)
        return col
    }

    private fun buildHealPanel(ctx: Context): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val vitalsRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fun makeVitalPill(label: String, colorHex: String): Pair<LinearLayout, TextView> {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(7), dp(5), dp(7), dp(5))
                background = makeBg(Color.argb(220, 15, 23, 42), 6, Color.argb(55, 148, 163, 184), 1)
            }
            val l = TextView(ctx).apply { text = label; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(colorHex)) }
            val v = TextView(ctx).apply { text = "--%"; textSize = 11f; setTypeface(null, Typeface.BOLD); setTextColor(Color.WHITE); gravity = Gravity.END }
            box.addView(l, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            box.addView(v)
            return Pair(box, v)
        }
        val (hpBox, hpVal) = makeVitalPill("HP", "#F87171")
        val (mpBox, mpVal) = makeVitalPill("MP", "#60A5FA")
        vitalHpTv = hpVal
        vitalMpTv = mpVal
        vitalsRow.addView(hpBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(5) })
        vitalsRow.addView(mpBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(vitalsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        fun addHealRow(label: String, initChecked: Boolean, initVal: Int, maxVal: Int, onChange: (Boolean, Int) -> Unit): Pair<CheckBox, TextView> {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(5), dp(3), dp(6), dp(3))
                background = makeBg(Color.argb(185, 30, 41, 59), 6, Color.argb(50, 148, 163, 184), 1)
            }
            var curVal = initVal
            val cb = CheckBox(ctx).apply {
                text = label
                textSize = 11f
                setTextColor(Color.WHITE)
                isChecked = initChecked
            }
            val valTv = TextView(ctx).apply {
                text = "$curVal%"
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                minWidth = dp(34)
            }
            cb.setOnCheckedChangeListener { _, checked -> onChange(checked, curVal) }
            val minus = makeStepBtn(ctx, "-") {
                curVal = (curVal - 5).coerceIn(10, maxVal)
                valTv.text = "$curVal%"
                onChange(cb.isChecked, curVal)
            }
            val plus = makeStepBtn(ctx, "+") {
                curVal = (curVal + 5).coerceIn(10, maxVal)
                valTv.text = "$curVal%"
                onChange(cb.isChecked, curVal)
            }
            row.addView(cb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(minus)
            row.addView(valTv)
            row.addView(plus)
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })
            return Pair(cb, valTv)
        }

        val (c1, v1) = addHealRow("Cura", engine.isHealSpellEnabled, engine.healSpellThreshold, 95) { on, thr ->
            engine.isHealSpellEnabled = on; engine.healSpellThreshold = thr; saveAndSyncHealing()
        }
        healSpellCheck = c1; healSpellValTv = v1

        val (c2, v2) = addHealRow("Poção HP", engine.isHpPotEnabled, engine.hpPotThreshold, 95) { on, thr ->
            engine.isHpPotEnabled = on; engine.hpPotThreshold = thr; saveAndSyncHealing()
        }
        hpPotCheck = c2; hpPotValTv = v2

        val (c3, v3) = addHealRow("Poção MP", engine.isMpPotEnabled, engine.mpPotThreshold, 95) { on, thr ->
            engine.isMpPotEnabled = on; engine.mpPotThreshold = thr; saveAndSyncHealing()
        }
        mpPotCheck = c3; mpPotValTv = v3

        val (c4, v4) = addHealRow("Alarme", engine.isLowHpAlertEnabled, engine.lowHpAlertThreshold, 80) { on, thr ->
            engine.isLowHpAlertEnabled = on; engine.lowHpAlertThreshold = thr; saveAndSyncHealing()
        }
        lowHpAlertCheck = c4; lowHpValTv = v4

        return col
    }

    private fun saveAndSyncHealing() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putInt("heal_spell_thr", engine.healSpellThreshold)
            .putInt("hp_pot_thr", engine.hpPotThreshold)
            .putInt("mp_pot_thr", engine.mpPotThreshold)
            .putInt("low_hp_alert_thr", engine.lowHpAlertThreshold)
            .putBoolean("heal_spell_on", engine.isHealSpellEnabled)
            .putBoolean("hp_pot_on", engine.isHpPotEnabled)
            .putBoolean("mp_pot_on", engine.isMpPotEnabled)
            .putBoolean("low_hp_alert_on", engine.isLowHpAlertEnabled)
            .apply()
        if (engine.isHealingActive()) {
            ensureHudClearOfVitals()
            autoUnpauseIfNeeded()
            ensureLoopRunning(forceRestart = true)
        } else {
            stopLoopIfIdle()
        }
    }

    private fun buildMagiaPanel(ctx: Context): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(ctx).apply {
            text = "MAGIAS & M. DEF (TEMPO / MOBS)"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        }
        col.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(3) })

        // v126: Botão mestre para ativar ou desativar TODAS as suas magias salvas de uma vez!
        spellMasterAllBtn = makeActionBtn(ctx, "⚡ Todas Magias: OFF", "#1E293B") { toggleAllSpellsMasterAction() }
        col.addView(spellMasterAllBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        spellSubTabBtns.clear()

        // Grade compacta de sub-abas: 3 colunas x 3 linhas (Magia 1..5 + M. Def 1..4)
        for (rowIdx in 0 until 3) {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            for (colIdx in 0 until 3) {
                val idx = rowIdx * 3 + colIdx
                if (idx >= spellSlots.size) break
                val slot = spellSlots[idx]
                val chip = TextView(ctx).apply {
                    text = slot.label
                    textSize = 8.5f
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(dp(2), dp(4), dp(2), dp(4))
                    setOnClickListener {
                        selectedSpellKey = slot.key
                        refreshMagiaPanelUi()
                    }
                }
                spellSubTabBtns[slot.key] = chip
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (colIdx < 2) marginEnd = dp(2)
                }
                row.addView(chip, lp)
            }
            col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })
        }

        // Card compacto de configuração da magia selecionada
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(5), dp(5), dp(5), dp(5))
            background = makeBg(Color.argb(220, 15, 23, 42), 7, Color.argb(90, 56, 189, 248), 1)
        }

        spellTitleTv = TextView(ctx).apply {
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        card.addView(spellTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        // v119: Campo para nomear cada magia com o nome exato da sua barra no Kakele
        val nameRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val nameEdit = EditText(ctx).apply {
            hint = "Nome da magia..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 10f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(6), dp(3), dp(6), dp(3))
            background = makeBg(Color.argb(230, 30, 41, 59), 5, Color.argb(80, 148, 163, 184), 1)
            setOnFocusChangeListener { _, hasFocus -> setHudFocusable(hasFocus) }
            setOnClickListener { setHudFocusable(true); requestFocus() }
        }
        spellNameEdit = nameEdit
        val saveNameBtn = makeActionBtn(ctx, "✓ Nome", "#0F766E") {
            val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@makeActionBtn
            val typed = spellNameEdit?.text?.toString()?.trim().orEmpty()
            slot.label = if (typed.isNotEmpty()) typed.take(18) else slot.defaultLabel
            saveSpellSlot(slot)
            setHudFocusable(false)
            spellNameEdit?.clearFocus()
            refreshMagiaPanelUi()
            setStatusText("Magia renomeada: ${slot.label}")
        }
        nameRow.addView(nameEdit, LinearLayout.LayoutParams(0, dp(28), 1f).apply { marginEnd = dp(3) })
        nameRow.addView(saveNameBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(nameRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        val topBtnsRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        spellToggleBtn = makeActionBtn(ctx, "Status: OFF", "#1E293B") {
            val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@makeActionBtn
            if (!slot.enabled && slot.key != "magia_4" && (slot.point.x <= 0f || slot.point.y <= 0f)) {
                setStatusText("Calibre a posição de ${slot.label} primeiro!")
                return@makeActionBtn
            }
            slot.enabled = !slot.enabled
            slot.inPreset = slot.enabled
            if (slot.enabled) slot.lastCastTime = 0L
            saveSpellSlot(slot)
            syncCustomSpellsToEngine()
            if (slot.enabled) {
                autoUnpauseIfNeeded()
                ensureLoopRunning(forceRestart = true)
            } else {
                stopLoopIfIdle()
            }
            refreshMagiaPanelUi()
            val mobDesc = if (slot.minMobs > 0) " ≥${slot.minMobs}mobs" else ""
            setStatusText("${slot.label}: ${if (slot.enabled) "ON (${slot.intervalSec}s$mobDesc)" else "OFF"}")
        }
        spellCalibBtn = makeActionBtn(ctx, "🎯 Calibrar", "#0284C7") {
            val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@makeActionBtn
            openCalibrationOverlay("spell_${slot.key}")
        }
        topBtnsRow.addView(spellToggleBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        topBtnsRow.addView(spellCalibBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(topBtnsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        val timerLbl = TextView(ctx).apply {
            text = "Renovar a cada (segundos):"
            textSize = 9.5f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        card.addView(timerLbl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })

        val timerRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val minusBtn = makeActionBtn(ctx, "-10s", "#334155") { adjustSelectedSpellTimer(-10) }
        val edit = EditText(ctx).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setTextColor(Color.WHITE)
            textSize = 10.5f
            gravity = Gravity.CENTER
            isSingleLine = true
            setPadding(dp(3), dp(3), dp(3), dp(3))
            background = makeBg(Color.argb(230, 30, 41, 59), 5, Color.argb(80, 148, 163, 184), 1)
            setOnFocusChangeListener { _, hasFocus -> setHudFocusable(hasFocus) }
            setOnClickListener { setHudFocusable(true); requestFocus() }
        }
        spellTimerEdit = edit
        val plusBtn = makeActionBtn(ctx, "+10s", "#334155") { adjustSelectedSpellTimer(10) }
        val okBtn = makeActionBtn(ctx, "OK", "#15803D") {
            val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@makeActionBtn
            val v = spellTimerEdit?.text?.toString()?.trim()?.toIntOrNull()
            if (v != null && v >= 1) {
                slot.intervalSec = v.coerceIn(1, 3600)
                saveSpellSlot(slot)
                refreshMagiaPanelUi()
                setHudFocusable(false)
                setStatusText("${slot.label}: tempo salvo (${slot.intervalSec}s)")
            } else {
                setStatusText("Digite um tempo em segundos (ex: 5, 30, 180)")
            }
        }
        timerRow.addView(minusBtn, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(2) })
        timerRow.addView(edit, LinearLayout.LayoutParams(0, dp(28), 1f).apply { marginEnd = dp(2) })
        timerRow.addView(plusBtn, LinearLayout.LayoutParams(dp(38), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(2) })
        timerRow.addView(okBtn, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
        card.addView(timerRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(3) })

        val presetRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val presets = listOf("5s" to 5, "30s" to 30, "50s" to 50, "1m" to 60, "3m" to 180)
        for ((i, p) in presets.withIndex()) {
            val b = makeActionBtn(ctx, p.first, "#1E293B") {
                val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@makeActionBtn
                slot.intervalSec = p.second
                saveSpellSlot(slot)
                refreshMagiaPanelUi()
                setStatusText("${slot.label}: ${p.second}s")
            }
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i < presets.lastIndex) marginEnd = dp(2)
            }
            presetRow.addView(b, lp)
        }
        card.addView(presetRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        val mobLbl = TextView(ctx).apply {
            text = "Ativar somente com mobs na tela:"
            textSize = 9.5f
            setTextColor(Color.parseColor("#CBD5E1"))
        }
        card.addView(mobLbl, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(2) })

        spellMobBtns.clear()
        val mobRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val mobOptions = listOf("Sempre" to 0, "2+" to 2, "3+" to 3, "4+" to 4, "5+" to 5)
        for ((i, opt) in mobOptions.withIndex()) {
            val mb = TextView(ctx).apply {
                text = opt.first
                textSize = 9f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setPadding(dp(2), dp(4), dp(2), dp(4))
                setOnClickListener {
                    val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return@setOnClickListener
                    slot.minMobs = opt.second
                    saveSpellSlot(slot)
                    syncCustomSpellsToEngine()
                    refreshMagiaPanelUi()
                    val desc = if (opt.second == 0) "Sempre (no tempo)" else "≥ ${opt.second} mobs"
                    setStatusText("${slot.label}: $desc")
                }
            }
            spellMobBtns[opt.second] = mb
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i < mobOptions.lastIndex) marginEnd = dp(2)
            }
            mobRow.addView(mb, lp)
        }
        card.addView(mobRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        col.addView(card, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })

        // v128: Atalho direto na aba Magia para salvar/enviar Backup Completo (Magias + Calibs + Rotas + Setup)
        val magiaBackupRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val saveAllMagiaBtn = makeActionBtn(ctx, "💾 Salvar Tudo", "#0F766E") { exportHuntsToPhoneAction() }
        val loadAllMagiaBtn = makeActionBtn(ctx, "📂 Carregar", "#4338CA") { importHuntsFromPhoneAction() }
        val shareMagiaBtn = makeActionBtn(ctx, "📤", "#0369A1") { shareBackupJsonAction() }
        magiaBackupRow.addView(saveAllMagiaBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        magiaBackupRow.addView(loadAllMagiaBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        magiaBackupRow.addView(shareMagiaBtn, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(magiaBackupRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(5) })

        refreshMagiaPanelUi()
        return col
    }

    private fun adjustSelectedSpellTimer(deltaSec: Int) {
        val slot = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return
        slot.intervalSec = (slot.intervalSec + deltaSec).coerceIn(1, 3600)
        saveSpellSlot(slot)
        refreshMagiaPanelUi()
        setStatusText("${slot.label}: ${slot.intervalSec}s")
    }

    private fun refreshMagiaPanelUi() {
        for (slot in spellSlots) {
            val btn = spellSubTabBtns[slot.key] ?: continue
            val isSel = slot.key == selectedSpellKey
            val bgCol = when {
                isSel && slot.isDef -> Color.parseColor("#1D4ED8")
                isSel -> Color.parseColor("#7C3AED")
                slot.enabled -> Color.parseColor("#065F46")
                else -> Color.parseColor("#1E293B")
            }
            val borderCol = when {
                isSel -> Color.parseColor("#38BDF8")
                slot.enabled -> Color.parseColor("#34D399")
                else -> Color.argb(70, 148, 163, 184)
            }
            btn.text = if (slot.enabled) "● ${slot.label}" else slot.label
            btn.setTextColor(Color.WHITE)
            btn.background = makeBg(bgCol, 5, borderCol, 1)
        }

        val cur = spellSlots.firstOrNull { it.key == selectedSpellKey } ?: return
        val calibOk = cur.point.x > 0f && cur.point.y > 0f
        val autoPurple = !calibOk && cur.key == "magia_4"
        val posLabel = when {
            calibOk -> "Calib. ✓"
            autoPurple -> "Auto (Roxa) ✓"
            else -> "Sem pos."
        }
        val mobInfo = if (cur.minMobs > 0) " • ≥${cur.minMobs} mobs" else ""
        spellTitleTv?.text = "${cur.label}$mobInfo • $posLabel"
        if (spellNameEdit?.hasFocus() != true) {
            spellNameEdit?.setText(cur.label)
        }
        spellToggleBtn?.text = if (cur.enabled) "${cur.label}: ON (${cur.intervalSec}s)" else "${cur.label}: OFF"
        spellToggleBtn?.background = if (cur.enabled) {
            makeBg(Color.parseColor("#15803D"), 6, Color.parseColor("#4ADE80"), 1)
        } else {
            makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        }
        spellCalibBtn?.text = if (calibOk) "🎯 Recalibrar ✓" else "🎯 Calibrar"
        spellTimerEdit?.setText(cur.intervalSec.toString())
        for ((minVal, btn) in spellMobBtns) {
            val active = cur.minMobs == minVal
            btn.background = makeBg(
                if (active) Color.parseColor("#7C3AED") else Color.parseColor("#1E293B"),
                5,
                if (active) Color.parseColor("#C084FC") else Color.argb(70, 148, 163, 184),
                1
            )
        }
        val activeCnt = spellSlots.count { it.enabled }
        val presetCnt = spellSlots.count { it.inPreset && ((it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4") }
        spellMasterAllBtn?.text = if (activeCnt > 0) {
            "⚡ Todas Magias: ON ($activeCnt ativas)"
        } else if (presetCnt > 0) {
            "⚡ Ativar Todas Salvas ($presetCnt)"
        } else {
            "⚡ Todas Magias: OFF"
        }
        spellMasterAllBtn?.background = if (activeCnt > 0) {
            makeBg(Color.parseColor("#15803D"), 6, Color.parseColor("#4ADE80"), 1)
        } else {
            makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        }
        refreshMasterSetupButtonUi()
    }

    private fun toggleAllSpellsMasterAction() {
        val anyOn = spellSlots.any { it.enabled }
        if (anyOn) {
            // Salva as que estavam ligadas no preset antes de desligar todas!
            for (s in spellSlots) {
                if (s.enabled) s.inPreset = true
                s.enabled = false
                saveSpellSlot(s)
            }
            syncCustomSpellsToEngine()
            stopLoopIfIdle()
            refreshMagiaPanelUi()
            setStatusText("⚡ Todas as magias desligadas (perfil mantido!)")
        } else {
            // Liga todas do preset; se ainda não houver preset marcado, liga todas que já estiverem calibradas!
            val presetTargets = spellSlots.filter { it.inPreset && ((it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4") }
            val targets = if (presetTargets.isNotEmpty()) {
                presetTargets
            } else {
                spellSlots.filter { (it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4" }
            }
            if (targets.isEmpty()) {
                setStatusText("Calibre ao menos 1 magia antes!")
                return
            }
            for (s in targets) {
                s.enabled = true
                s.inPreset = true
                s.lastCastTime = 0L
                saveSpellSlot(s)
            }
            syncCustomSpellsToEngine()
            autoUnpauseIfNeeded()
            ensureLoopRunning(forceRestart = true)
            refreshMagiaPanelUi()
            setStatusText("⚡ ${targets.size} magia(s) ativadas de uma vez!")
        }
    }

    private fun applyIgnoredCreaturesRaw(raw: String, savePrefs: Boolean) {
        ignoredCreaturesRaw = raw.trim()
        engine.setIgnoredCreatureNamesRaw(ignoredCreaturesRaw)
        if (savePrefs) {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString("ignored_creatures_csv", ignoredCreaturesRaw).apply()
        }
        if (ignoreMobEdit?.hasFocus() != true) {
            ignoreMobEdit?.setText(ignoredCreaturesRaw)
        }
        refreshIgnoredCreaturesUi()
    }

    private fun refreshIgnoredCreaturesUi() {
        ignoreMobInfoTv?.text = if (ignoredCreaturesRaw.isBlank()) {
            "Atacando todas as criaturas (nenhuma ignorada)"
        } else {
            "Ativo: ignorando $ignoredCreaturesRaw"
        }
    }

    private fun saveCurrentSetupPresetAction() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        for (s in spellSlots) {
            s.inPreset = s.enabled
            saveSpellSlot(s)
        }
        prefs.edit()
            .putBoolean("setup_saved", true)
            .putBoolean("setup_auto_atk", engine.isAutoAtkEnabled)
            .putBoolean("setup_combo_atk", engine.isComboAtkEnabled)
            .putBoolean("setup_hur", engine.isAutoHurEnabled)
            .putBoolean("setup_atks", engine.isAutoAtkSEnabled)
            .putBoolean("setup_heal_spell", engine.isHealSpellEnabled)
            .putBoolean("setup_hp_pot", engine.isHpPotEnabled)
            .putBoolean("setup_mp_pot", engine.isMpPotEnabled)
            .putBoolean("setup_low_hp", engine.isLowHpAlertEnabled)
            .putString("ignored_creatures_csv", ignoredCreaturesRaw)
            .apply()
        refreshMagiaPanelUi()
        refreshMasterSetupButtonUi()
        setStatusText("💾 Meu Setup salvo (Magias, Heal, Combo e Auto Atk)!")
    }

    private fun refreshMasterSetupButtonUi() {
        val runningNow = !engine.isPaused && (
            engine.isAutoAtkEnabled || engine.isComboAtkEnabled ||
                engine.isAutoHurEnabled || engine.isAutoAtkSEnabled ||
                engine.isHealingActive() || spellSlots.any { it.enabled }
            )
        masterSetupBtn?.text = if (runningNow) "⏹ Desligar Tudo" else "⚡ Ligar Meu Setup"
        masterSetupBtn?.background = if (runningNow) {
            makeBg(Color.parseColor("#B91C1C"), 6, Color.parseColor("#F87171"), 1)
        } else {
            makeBg(Color.parseColor("#0F766E"), 6, Color.parseColor("#2DD4BF"), 1)
        }
    }

    private fun toggleMasterSetupAction() {
        val runningNow = !engine.isPaused && (
            engine.isAutoAtkEnabled || engine.isComboAtkEnabled ||
                engine.isAutoHurEnabled || engine.isAutoAtkSEnabled ||
                engine.isHealingActive() || spellSlots.any { it.enabled }
            )
        if (runningNow) {
            // Desliga todas as funções preservando o preset salvo!
            if (engine.isAutoAtkEnabled) toggleAutoAtkAction()
            if (engine.isComboAtkEnabled) toggleComboAtkAction()
            if (engine.isAutoHurEnabled) toggleHurAction()
            if (engine.isAutoAtkSEnabled) toggleAtkSAction()
            if (engine.isWaypointsEnabled) toggleWaypointsAction()
            for (s in spellSlots) {
                if (s.enabled) s.inPreset = true
                s.enabled = false
                saveSpellSlot(s)
            }
            syncCustomSpellsToEngine()
            engine.isHealSpellEnabled = false
            engine.isHpPotEnabled = false
            engine.isMpPotEnabled = false
            healSpellCheck?.isChecked = false
            hpPotCheck?.isChecked = false
            mpPotCheck?.isChecked = false
            stopLoopIfIdle()
            refreshMagiaPanelUi()
            refreshMasterSetupButtonUi()
            setStatusText("⏹ Tudo desligado! Toque ⚡ Ligar Meu Setup para retomar.")
            return
        }

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val hasSetup = prefs.getBoolean("setup_saved", false)
        autoUnpauseIfNeeded()

        // 1) Ativa magias do perfil salvo (ou calibradas)
        val presetSpells = spellSlots.filter { it.inPreset && ((it.point.x > 0f && it.point.y > 0f) || it.key == "magia_4") }
        val toEnableSpells = if (presetSpells.isNotEmpty()) presetSpells else spellSlots.filter { it.point.x > 0f && it.point.y > 0f }
        for (s in toEnableSpells) {
            s.enabled = true
            s.inPreset = true
            s.lastCastTime = 0L
            saveSpellSlot(s)
        }
        syncCustomSpellsToEngine()

        // 2) Restaura Heal salvo
        val wantHeal = prefs.getBoolean("setup_heal_spell", prefs.getBoolean("heal_spell_on", false))
        val wantHp = prefs.getBoolean("setup_hp_pot", prefs.getBoolean("hp_pot_on", false))
        val wantMp = prefs.getBoolean("setup_mp_pot", prefs.getBoolean("mp_pot_on", false))
        val wantAlert = prefs.getBoolean("setup_low_hp", prefs.getBoolean("low_hp_alert_on", false))
        engine.isHealSpellEnabled = wantHeal; healSpellCheck?.isChecked = wantHeal
        engine.isHpPotEnabled = wantHp; hpPotCheck?.isChecked = wantHp
        engine.isMpPotEnabled = wantMp; mpPotCheck?.isChecked = wantMp
        engine.isLowHpAlertEnabled = wantAlert; lowHpAlertCheck?.isChecked = wantAlert

        // 3) Restaura Combo / Hur / AtkS / Auto Atk
        if (prefs.getBoolean("setup_combo_atk", false) && !engine.isComboAtkEnabled) toggleComboAtkAction()
        if (prefs.getBoolean("setup_hur", false) && !engine.isAutoHurEnabled) toggleHurAction()
        if (prefs.getBoolean("setup_atks", false) && !engine.isAutoAtkSEnabled) toggleAtkSAction()
        if ((!hasSetup || prefs.getBoolean("setup_auto_atk", true)) && !engine.isAutoAtkEnabled) toggleAutoAtkAction()

        ensureLoopRunning(forceRestart = true)
        refreshMagiaPanelUi()
        refreshMasterSetupButtonUi()
        setStatusText("⚡ Meu Setup ATIVADO (${toEnableSpells.size} magias)!")
    }

    private fun buildFullBackupJsonObject(): JSONObject {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val root = JSONObject()
        root.put("__aether_backup__", 126)
        root.put("hunts", JSONObject(savedHunts.toString()))

        val spellsArr = JSONArray()
        for (s in spellSlots) {
            spellsArr.put(JSONObject().apply {
                put("key", s.key)
                put("label", s.label)
                put("enabled", s.enabled)
                put("inPreset", s.inPreset || s.enabled)
                put("sec", s.intervalSec)
                put("mobs", s.minMobs)
                put("x", s.point.x.toDouble())
                put("y", s.point.y.toDouble())
            })
        }
        root.put("spells", spellsArr)

        val calibsObj = JSONObject()
        for (k in calibBaseLabels.keys) {
            val x = prefs.getFloat("${k}_x", 0f)
            val y = prefs.getFloat("${k}_y", 0f)
            if (x > 0f && y > 0f) {
                calibsObj.put(k, JSONObject().put("x", x.toDouble()).put("y", y.toDouble()))
            }
        }
        root.put("calibs", calibsObj)

        root.put("heal", JSONObject().apply {
            put("healOn", engine.isHealSpellEnabled); put("healThr", engine.healSpellThreshold)
            put("hpOn", engine.isHpPotEnabled); put("hpThr", engine.hpPotThreshold)
            put("mpOn", engine.isMpPotEnabled); put("mpThr", engine.mpPotThreshold)
            put("alertOn", engine.isLowHpAlertEnabled); put("alertThr", engine.lowHpAlertThreshold)
        })
        root.put("ignoredCreatures", ignoredCreaturesRaw)
        root.put("setup", JSONObject().apply {
            put("autoAtk", engine.isAutoAtkEnabled || prefs.getBoolean("setup_auto_atk", true))
            put("comboAtk", engine.isComboAtkEnabled || prefs.getBoolean("setup_combo_atk", false))
            put("hur", engine.isAutoHurEnabled || prefs.getBoolean("setup_hur", false))
            put("atks", engine.isAutoAtkSEnabled || prefs.getBoolean("setup_atks", false))
        })
        return root
    }

    private fun parseValidHuntsJson(text: String?): JSONObject? {
        if (text.isNullOrBlank()) return null
        val trimmed = text.trim()
        val startIdx = trimmed.indexOf('{')
        val endIdx = trimmed.lastIndexOf('}')
        if (startIdx < 0 || endIdx <= startIdx) return null
        val sub = trimmed.substring(startIdx, endIdx + 1)
        return try {
            val obj = JSONObject(sub)
            if (obj.has("__aether_backup__")) {
                return obj
            }
            var validCount = 0
            val it = obj.keys()
            while (it.hasNext()) {
                val k = it.next()
                val arr = obj.optJSONArray(k)
                if (arr != null && arr.length() > 0) {
                    val first = arr.optJSONObject(0)
                    if (first != null && (first.has("wx") || first.has("isGlobalCoord") || first.has("tpl"))) {
                        validCount++
                    }
                }
            }
            if (validCount > 0) obj else null
        } catch (_: Exception) {
            null
        }
    }

    private fun shareBackupJsonAction() {
        if (savedHunts.length() == 0 && draftWaypoints.isNotEmpty()) {
            saveCurrentHuntAction()
        }
        val jsonText = buildFullBackupJsonObject().toString()
        runCatching {
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Backup AetherBot Kakele (Rotas + Magias + Config)")
                putExtra(Intent.EXTRA_TEXT, jsonText)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(sendIntent, "Salvar/Enviar Backup (WhatsApp, Notas...)").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chooser)
            setStatusText("📤 Envie o texto pro seu WhatsApp/Notas para restaurar sempre!")
        }.onFailure {
            setStatusText("Não foi possível abrir compartilhamento: ${it.message}")
        }
    }

    /**
     * v134: Abre/atualiza o painel inline de Telemetria dentro da aba Cave (sem abrir aba escondida atrás do HUD!).
     */
    private fun toggleTelemetryPanelAction() {
        val box = telemetryBox ?: return
        val summary = engine.routeNavigator.telemetrySummary()
        telemetrySummaryTv?.text = summary
        if (box.visibility == View.VISIBLE) {
            box.visibility = View.GONE
        } else {
            box.visibility = View.VISIBLE
        }
        setStatusText("📊 $summary")
    }

    private fun copyTelemetryCsvAction() {
        if (engine.routeNavigator.telemetryCount() == 0) {
            setStatusText("📊 Sem telemetria ainda! Ligue Waypoints e ande alguns segundos.")
            return
        }
        val csv = engine.routeNavigator.exportTelemetryCsv()
        val summary = engine.routeNavigator.telemetrySummary()
        telemetrySummaryTv?.text = summary
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("AetherBot Telemetria CSV", csv))
        }
        setStatusText("📋 CSV copiado! ($summary) — cole no chat para analisar.")
    }

    private fun saveTelemetryCsvToDownloadsAction() {
        if (engine.routeNavigator.telemetryCount() == 0) {
            setStatusText("📊 Sem telemetria ainda! Ligue Waypoints e ande alguns segundos.")
            return
        }
        val csv = engine.routeNavigator.exportTelemetryCsv()
        val fileName = "AetherBot_Telemetria.csv"
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val relPath = "${Environment.DIRECTORY_DOWNLOADS}/KakeleBot/"
                val resolver = contentResolver
                runCatching {
                    resolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?",
                        arrayOf(fileName, relPath)
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                }
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri, "wt")?.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
                    setStatusText("💾 Salvo em Downloads/KakeleBot/$fileName (${engine.routeNavigator.telemetryCount()} passos)")
                    return
                }
            }
            val dir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir, "KakeleBot")
            dir.mkdirs()
            val f = File(dir, fileName)
            f.writeText(csv, Charsets.UTF_8)
            setStatusText("💾 Salvo em ${f.absolutePath}")
        } catch (e: Throwable) {
            setStatusText("Erro ao salvar CSV: ${e.message}")
        }
    }

    private fun shareTelemetryAction() {
        if (engine.routeNavigator.telemetryCount() == 0) {
            setStatusText("📊 Sem telemetria ainda! Ligue Waypoints e ande alguns segundos.")
            return
        }
        val csv = engine.routeNavigator.exportTelemetryCsv()
        runCatching {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("AetherBot Telemetria CSV", csv))
        }
        // Minimiza o HUD primeiro para a janela de compartilhamento aparecer limpa na frente!
        if (!isMinimized) {
            setMinimizedState(true)
        }
        runCatching {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "AetherBot Telemetria de Rota (CSV)")
                putExtra(Intent.EXTRA_TEXT, csv)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(send, "Enviar Telemetria de Rota (CSV)").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(chooser)
        }
        setStatusText("📤 Compartilhando CSV (${engine.routeNavigator.telemetryCount()} passos)...")
    }

    private fun exportHuntsToPhoneAction() {
        if (savedHunts.length() == 0 && draftWaypoints.isNotEmpty()) {
            saveCurrentHuntAction()
        }
        val jsonText = buildFullBackupJsonObject().toString(2)
        val fileName = "KakeleBot_Hunts.json"
        var savedWhere = ""
        try {
            // 1) MediaStore.Downloads em subpasta própria (Downloads/KakeleBot/) para evitar conflito com arquivos antigos de outro APK
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val resolver = contentResolver
                    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    val sel = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
                    val args = arrayOf("KakeleBot_Hunts%.json")
                    resolver.query(collection, arrayOf(MediaStore.Downloads._ID), sel, args, null)?.use { c ->
                        while (c.moveToNext()) {
                            runCatching { resolver.delete(ContentUris.withAppendedId(collection, c.getLong(0)), null, null) }
                        }
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/KakeleBot")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(collection, values)
                    if (uri != null) {
                        resolver.openOutputStream(uri)?.use { out ->
                            out.write(jsonText.toByteArray(Charsets.UTF_8))
                        }
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        savedWhere = "Downloads/KakeleBot"
                    }
                }
            }
            // 2) Fallback direto em pastas públicas (funciona quando o sistema permite escrita direta)
            runCatching {
                @Suppress("DEPRECATION")
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val kbDir = File(dlDir, "KakeleBot")
                if (!kbDir.exists()) kbDir.mkdirs()
                File(kbDir, fileName).writeText(jsonText, Charsets.UTF_8)
                if (savedWhere.isEmpty()) savedWhere = "Downloads/KakeleBot"
            }
            // 3) Backups internos do app
            runCatching { File(getExternalFilesDir(null), fileName).writeText(jsonText, Charsets.UTF_8) }
            runCatching { File(filesDir, "KakeleBot_Hunts_backup.json").writeText(jsonText, Charsets.UTF_8) }
            // 4) v116: Foca o HUD por 120ms para que o Android 10-15 permita copiar para a Área de Transferência!
            if (savedWhere.isEmpty()) savedWhere = "App"
            val finalWhere = savedWhere
            val countSaved = savedHunts.length()
            setHudFocusable(true)
            mainHandler.postDelayed({
                var copied = false
                runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    cm?.setPrimaryClip(ClipData.newPlainText("KakeleBot_Hunts", jsonText))
                    copied = true
                }
                setHudFocusable(false)
                val clipHint = if (copied) " + Copiado!" else "!"
                val spellsCalib = spellSlots.count { it.point.x > 0f && it.point.y > 0f }
                setStatusText("💾 Backup ($countSaved hunts, $spellsCalib magias) salvo ($finalWhere)$clipHint")
            }, 120L)
        } catch (e: Exception) {
            setHudFocusable(false)
            setStatusText("Erro ao salvar no celular: ${e.message}")
        }
    }

    private fun applyImportedHuntsObject(imported: JSONObject, loadedFrom: String): Boolean {
        val isFullBackup = imported.has("__aether_backup__")
        val huntsObj = if (isFullBackup) imported.optJSONObject("hunts") ?: JSONObject() else imported

        var count = 0
        var lastKey = ""
        val keys = huntsObj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = huntsObj.optJSONArray(k) ?: continue
            savedHunts.put(k, arr)
            lastKey = k
            count++
        }
        var restoredConfig = false
        if (isFullBackup) {
            // Restaura calibrações
            imported.optJSONObject("calibs")?.let { calibs ->
                val cKeys = calibs.keys()
                while (cKeys.hasNext()) {
                    val ck = cKeys.next()
                    val cObj = calibs.optJSONObject(ck) ?: continue
                    val pt = PointF(cObj.optDouble("x", 0.0).toFloat(), cObj.optDouble("y", 0.0).toFloat())
                    if (pt.x > 0f && pt.y > 0f) {
                        when (ck) {
                            "attackBtn" -> engine.attackButton = pt
                            "chaseBtn" -> engine.chaseButton = pt
                            "hurBtn" -> engine.hurButton = pt
                            "atkSBtn" -> engine.atkSButton = pt
                            "comboAtkSpeedBtn" -> engine.comboAtkSpeedButton = pt
                            "comboDmgBtn" -> engine.comboDmgButton = pt
                            "comboLeechBtn" -> engine.comboLeechButton = pt
                            "healSpellBtn" -> engine.healSpellButton = pt
                            "hpPotBtn" -> engine.hpPotButton = pt
                            "mpPotBtn" -> engine.mpPotButton = pt
                            "touchpadCenter" -> engine.touchpadCenter = pt
                            "minimapCenter" -> engine.minimapCenter = pt
                        }
                        saveCalibration(ck, pt)
                        restoredConfig = true
                    }
                }
            }
            // Restaura magias da aba Magia
            imported.optJSONArray("spells")?.let { sArr ->
                for (i in 0 until sArr.length()) {
                    val sObj = sArr.optJSONObject(i) ?: continue
                    val sKey = sObj.optString("key", "")
                    val slot = spellSlots.firstOrNull { it.key == sKey } ?: continue
                    val lbl = sObj.optString("label", "").trim()
                    if (lbl.isNotEmpty()) slot.label = lbl
                    slot.enabled = sObj.optBoolean("enabled", false)
                    slot.inPreset = sObj.optBoolean("inPreset", slot.enabled)
                    slot.intervalSec = sObj.optInt("sec", slot.intervalSec).coerceAtLeast(1)
                    slot.minMobs = sObj.optInt("mobs", slot.minMobs).coerceIn(0, 8)
                    val sx = sObj.optDouble("x", 0.0).toFloat()
                    val sy = sObj.optDouble("y", 0.0).toFloat()
                    if (sx > 0f && sy > 0f) slot.point = PointF(sx, sy)
                    slot.lastCastTime = 0L
                    saveSpellSlot(slot)
                    restoredConfig = true
                }
            }
            // Restaura Heal
            imported.optJSONObject("heal")?.let { hObj ->
                engine.isHealSpellEnabled = hObj.optBoolean("healOn", engine.isHealSpellEnabled)
                engine.healSpellThreshold = hObj.optInt("healThr", engine.healSpellThreshold)
                engine.isHpPotEnabled = hObj.optBoolean("hpOn", engine.isHpPotEnabled)
                engine.hpPotThreshold = hObj.optInt("hpThr", engine.hpPotThreshold)
                engine.isMpPotEnabled = hObj.optBoolean("mpOn", engine.isMpPotEnabled)
                engine.mpPotThreshold = hObj.optInt("mpThr", engine.mpPotThreshold)
                engine.isLowHpAlertEnabled = hObj.optBoolean("alertOn", engine.isLowHpAlertEnabled)
                engine.lowHpAlertThreshold = hObj.optInt("alertThr", engine.lowHpAlertThreshold)
                healSpellCheck?.isChecked = engine.isHealSpellEnabled
                hpPotCheck?.isChecked = engine.isHpPotEnabled
                mpPotCheck?.isChecked = engine.isMpPotEnabled
                lowHpAlertCheck?.isChecked = engine.isLowHpAlertEnabled
                healSpellValTv?.text = "${engine.healSpellThreshold}%"
                hpPotValTv?.text = "${engine.hpPotThreshold}%"
                mpPotValTv?.text = "${engine.mpPotThreshold}%"
                lowHpValTv?.text = "${engine.lowHpAlertThreshold}%"
                saveAndSyncHealing()
                restoredConfig = true
            }
            if (imported.has("ignoredCreatures")) {
                applyIgnoredCreaturesRaw(imported.optString("ignoredCreatures", ""), savePrefs = true)
                restoredConfig = true
            }
            imported.optJSONObject("setup")?.let { st ->
                val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                prefs.edit()
                    .putBoolean("setup_saved", true)
                    .putBoolean("setup_auto_atk", st.optBoolean("autoAtk", true))
                    .putBoolean("setup_combo_atk", st.optBoolean("comboAtk", false))
                    .putBoolean("setup_hur", st.optBoolean("hur", false))
                    .putBoolean("setup_atks", st.optBoolean("atks", false))
                    .apply()
            }
            syncComboPointsFromMagiaFallback()
            syncCustomSpellsToEngine()
            refreshCalibButtonsUi()
            refreshMagiaPanelUi()
        }

        if (count == 0 && !restoredConfig) {
            setStatusText("Nenhuma Hunt ou configuração válida no JSON!")
            return false
        }
        if (count > 0) {
            persistHunts()
            refreshHuntsSpinner(lastKey, loadIntoDraft = true)
        }
        pasteJsonBox?.visibility = View.GONE
        pasteJsonEdit?.setText("")
        setHudFocusable(false)
        val cfgTxt = if (restoredConfig) " + Magias/Config" else " (só rotas — use 💾 Salvar Tudo p/ incluir magias!)"
        setStatusText("📂 $count Hunt(s)$cfgTxt ($loadedFrom)")
        return true
    }

    private fun openPasteJsonFallback(reason: String) {
        pasteJsonBox?.visibility = View.VISIBLE
        setHudFocusable(true)
        pasteJsonEdit?.requestFocus()
        setStatusText(reason)
    }

    private fun importHuntsFromPhoneAction() {
        val fileName = "KakeleBot_Hunts.json"
        var imported: JSONObject? = null
        var loadedFrom = ""
        try {
            // 1) MediaStore.Downloads buscando KakeleBot_Hunts*.json (inclui "(1).json" e subpasta KakeleBot/)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val resolver = contentResolver
                    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                    val sel = "${MediaStore.Downloads.DISPLAY_NAME} LIKE ? OR ${MediaStore.Downloads.DISPLAY_NAME} LIKE ?"
                    val args = arrayOf("KakeleBot_Hunts%.json", "KakeleBot_Backup%.json")
                    resolver.query(collection, arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME), sel, args, "${MediaStore.Downloads.DATE_MODIFIED} DESC")?.use { c ->
                        while (c.moveToNext()) {
                            val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                            val txt = runCatching { resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } }.getOrNull()
                            val parsed = parseValidHuntsJson(txt)
                            if (parsed != null) {
                                if (imported == null || (parsed.has("__aether_backup__") && !imported!!.has("__aether_backup__"))) {
                                    imported = parsed
                                    loadedFrom = "Downloads/${c.getString(1)}"
                                }
                                if (imported!!.has("__aether_backup__")) break
                            }
                        }
                    }
                }
            }
            // 2) MediaStore.Files (cobre Downloads, Documents e subpastas)
            if (imported == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    val resolver = contentResolver
                    val collection = MediaStore.Files.getContentUri("external")
                    val sel = "${MediaStore.Files.FileColumns.DISPLAY_NAME} LIKE ?"
                    val args = arrayOf("KakeleBot_Hunts%.json")
                    resolver.query(collection, arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.DISPLAY_NAME), sel, args, "${MediaStore.Files.FileColumns.DATE_MODIFIED} DESC")?.use { c ->
                        while (c.moveToNext() && imported == null) {
                            val uri = ContentUris.withAppendedId(collection, c.getLong(0))
                            val txt = runCatching { resolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } }.getOrNull()
                            val parsed = parseValidHuntsJson(txt)
                            if (parsed != null) {
                                imported = parsed
                                loadedFrom = c.getString(1) ?: "Celular"
                            }
                        }
                    }
                }
            }
            // 3) Caminhos diretos (Downloads, Downloads/KakeleBot, Documents, pasta do app) ordenados pelo mais recente
            if (imported == null) {
                @Suppress("DEPRECATION")
                val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                @Suppress("DEPRECATION")
                val docDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                val candidates = mutableListOf<File>()
                runCatching {
                    candidates.add(File(File(dlDir, "KakeleBot"), fileName))
                    candidates.add(File(dlDir, fileName))
                    dlDir.listFiles { f -> f.isFile && f.name.startsWith("KakeleBot_Hunts") && f.name.endsWith(".json") }?.let { candidates.addAll(it) }
                    File(dlDir, "KakeleBot").listFiles { f -> f.isFile && f.name.startsWith("KakeleBot_Hunts") && f.name.endsWith(".json") }?.let { candidates.addAll(it) }
                    candidates.add(File(File(docDir, "KakeleBot"), fileName))
                    candidates.add(File(docDir, fileName))
                }
                getExternalFilesDir(null)?.let { candidates.add(File(it, fileName)) }
                candidates.add(File(filesDir, "KakeleBot_Hunts_backup.json"))

                val existing = candidates.filter { it.exists() && it.canRead() && it.length() > 2L }
                    .distinctBy { it.absolutePath }
                    .sortedByDescending { it.lastModified() }
                for (f in existing) {
                    val txt = runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
                    val parsed = parseValidHuntsJson(txt)
                    if (parsed != null) {
                        imported = parsed
                        loadedFrom = f.name
                        break
                    }
                }
            }
            if (imported != null && imported!!.has("__aether_backup__")) {
                applyImportedHuntsObject(imported!!, loadedFrom)
                return
            }

            // 4) v116: Foca o HUD por 120ms para o Android 10-15 liberar a leitura da Área de Transferência!
            // Se ainda não houver JSON copiado, abre a caixa "📋 Colar Rota JSON" direto no HUD!
            setHudFocusable(true)
            setStatusText("Lendo Área de Transferência...")
            mainHandler.postDelayed({
                var clipImported: JSONObject? = null
                runCatching {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    val clip = cm?.primaryClip
                    if (clip != null && clip.itemCount > 0) {
                        val txt = clip.getItemAt(0).coerceToText(this)?.toString()
                        clipImported = parseValidHuntsJson(txt)
                    }
                }
                if (clipImported != null && (imported == null || clipImported!!.has("__aether_backup__"))) {
                    applyImportedHuntsObject(clipImported!!, "Área de Transferência")
                } else if (imported != null) {
                    applyImportedHuntsObject(imported!!, loadedFrom)
                } else {
                    openPasteJsonFallback("Cole o JSON do backup/rota abaixo e toque em Importar!")
                }
            }, 120L)
        } catch (e: Exception) {
            setHudFocusable(false)
            setStatusText("Erro ao carregar: ${e.message}")
        }
    }

    private fun buildCavePanel(ctx: Context): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(ctx).apply {
            text = "WAYPOINTS POR MAPA (X, Y, Z)"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        }
        col.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })

        val selRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val sp = Spinner(ctx).apply {
            background = makeBg(Color.argb(230, 15, 23, 42), 5, Color.argb(80, 148, 163, 184), 1)
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        huntSpinner = sp
        sp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                (view as? TextView)?.apply { setTextColor(Color.WHITE); textSize = 11f }
                if (suppressSpinnerEvent) return
                if (position == lastSelectedSpinnerPos && (position == 0 || draftWaypoints.isNotEmpty())) return
                lastSelectedSpinnerPos = position
                onSelectHuntIndex(position)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        val delBtn = makeActionBtn(ctx, "🗑", "#991B1B") { deleteCurrentHunt() }
        selRow.addView(sp, LinearLayout.LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(4) })
        selRow.addView(delBtn, LinearLayout.LayoutParams(dp(34), dp(32)))
        col.addView(selRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        val edit = EditText(ctx).apply {
            hint = "Nome da Hunt..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 11f
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(7), dp(5), dp(7), dp(5))
            background = makeBg(Color.argb(230, 15, 23, 42), 5, Color.argb(80, 148, 163, 184), 1)
            setOnFocusChangeListener { _, hasFocus -> setHudFocusable(hasFocus) }
            setOnClickListener { setHudFocusable(true); requestFocus() }
        }
        huntNameEdit = edit
        col.addView(edit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        val recRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        recordRouteBtn = makeActionBtn(ctx, "⏺ Gravar Rota", "#B91C1C") {
            if (isRecordingRoute) stopRouteRecording(autoSave = true) else startRouteRecording()
        }
        captureWpBtn = makeActionBtn(ctx, "📍 +1", "#15803D") { captureMinimapWaypointAction() }
        recRow.addView(recordRouteBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        recRow.addView(captureWpBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(recRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        wpPreviewTv = TextView(ctx).apply {
            text = "Ligue 📐 Guia do Mapa, encaixe o Mapa dentro, desligue o Guia e toque em ⏺ Gravar Rota."
            textSize = 10f
            setTextColor(Color.parseColor("#7DD3FC"))
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = makeBg(Color.argb(220, 15, 23, 42), 5, Color.argb(55, 148, 163, 184), 1)
        }
        col.addView(wpPreviewTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        val btnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val saveBtn = makeActionBtn(ctx, "Salvar Hunt", "#0284C7") { saveCurrentHuntAction() }
        val undoBtn = makeActionBtn(ctx, "↩", "#7F1D1D") {
            if (draftWaypoints.isNotEmpty()) {
                draftWaypoints.removeAt(draftWaypoints.size - 1)
                renderWpPreview()
                setStatusText("Última posição removida")
            }
        }
        val clearBtn = makeActionBtn(ctx, "Limpar", "#334155") {
            draftWaypoints.clear()
            renderWpPreview()
            setStatusText("Waypoints limpos")
        }
        btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        btnRow.addView(undoBtn, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = dp(4) })
        btnRow.addView(clearBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(btnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        val fileRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val exportBtn = makeActionBtn(ctx, "💾 Salvar Tudo", "#0F766E") { exportHuntsToPhoneAction() }
        val importBtn = makeActionBtn(ctx, "📂 Carregar", "#4338CA") { importHuntsFromPhoneAction() }
        val shareBtn = makeActionBtn(ctx, "📤", "#0369A1") { shareBackupJsonAction() }
        fileRow.addView(exportBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        fileRow.addView(importBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        fileRow.addView(shareBtn, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(fileRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        // v134: Painel inline de Telemetria de Rota (mostra resumo dentro do HUD + Copiar / Salvar CSV / Enviar)
        val telemRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val telemBtn = makeActionBtn(ctx, "📊 Telemetria Rota", "#1D4ED8") { toggleTelemetryPanelAction() }
        val resetSpdBtn = makeActionBtn(ctx, "↻ Vel", "#334155") {
            engine.routeNavigator.resetSpeedCalibration()
            setStatusText("⚡ Calibração de velocidade resetada (Hur/Normal)")
        }
        telemRow.addView(telemBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        telemRow.addView(resetSpdBtn, LinearLayout.LayoutParams(dp(56), ViewGroup.LayoutParams.WRAP_CONTENT))
        col.addView(telemRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        val tBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = makeBg(Color.argb(235, 15, 23, 42), 6, Color.parseColor("#3B82F6"), 1)
        }
        val tSummary = TextView(ctx).apply {
            text = engine.routeNavigator.telemetrySummary()
            textSize = 9.5f
            setTextColor(Color.parseColor("#E2E8F0"))
        }
        telemetrySummaryTv = tSummary
        tBox.addView(tSummary, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })
        val tBtnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val tCopyBtn = makeActionBtn(ctx, "📋 Copiar", "#0F766E") { copyTelemetryCsvAction() }
        val tSaveBtn = makeActionBtn(ctx, "💾 Salvar CSV", "#4338CA") { saveTelemetryCsvToDownloadsAction() }
        val tShareBtn = makeActionBtn(ctx, "📤", "#0369A1") { shareTelemetryAction() }
        tBtnRow.addView(tCopyBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        tBtnRow.addView(tSaveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) })
        tBtnRow.addView(tShareBtn, LinearLayout.LayoutParams(dp(36), ViewGroup.LayoutParams.WRAP_CONTENT))
        tBox.addView(tBtnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        telemetryBox = tBox
        col.addView(tBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        // v116: Caixa inline "📋 Colar Rota JSON" (abre automaticamente se o Android 15 bloquear arquivo antigo)
        val pasteBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = makeBg(Color.argb(235, 15, 23, 42), 6, Color.parseColor("#6366F1"), 1)
        }
        val pasteTitle = TextView(ctx).apply {
            text = "📋 COLAR ROTA JSON (Android 15):"
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#A5B4FC"))
        }
        pasteBox.addView(pasteTitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        val pasteEdit = EditText(ctx).apply {
            hint = "Segure aqui e toque em Colar..."
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            textSize = 10f
            maxLines = 3
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(6), dp(5), dp(6), dp(5))
            background = makeBg(Color.argb(230, 30, 41, 59), 5, Color.argb(90, 148, 163, 184), 1)
            setOnFocusChangeListener { _, hasFocus -> setHudFocusable(hasFocus) }
            setOnClickListener { setHudFocusable(true); requestFocus() }
        }
        pasteJsonEdit = pasteEdit
        pasteBox.addView(pasteEdit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        val pasteBtnRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val pasteOkBtn = makeActionBtn(ctx, "✓ Importar JSON", "#15803D") {
            val txt = pasteJsonEdit?.text?.toString()
            val parsed = parseValidHuntsJson(txt)
            if (parsed != null) {
                applyImportedHuntsObject(parsed, "Texto Colado")
            } else {
                setStatusText("JSON inválido! Copie todo o conteúdo do arquivo KakeleBot_Hunts.json.")
            }
        }
        val pasteCancelBtn = makeActionBtn(ctx, "✕", "#334155") {
            pasteJsonBox?.visibility = View.GONE
            pasteJsonEdit?.setText("")
            setHudFocusable(false)
        }
        pasteBtnRow.addView(pasteOkBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) })
        pasteBtnRow.addView(pasteCancelBtn, LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT))
        pasteBox.addView(pasteBtnRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        pasteJsonBox = pasteBox
        col.addView(pasteBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        mapGuideBtn = makeActionBtn(ctx, "📐 Guia do Mapa: OFF", "#1E293B") { toggleMapGuideAction() }
        col.addView(mapGuideBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        val initModeLabel = wpModeLabel()
        wpModeBtn = makeActionBtn(ctx, initModeLabel, "#334155") { toggleWaypointModeAction() }
        col.addView(wpModeBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        // v104: Seletor de Waypoint inicial (#1 Normal ou Último Inverso)
        val startRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val btnPrevWp = makeActionBtn(ctx, "◀", "#1E293B") { stepManualStartWp(-1) }
        val btnFirstWp = makeActionBtn(ctx, "#1 ▶", "#1E293B") { setManualStartFirst() }
        val btnLastWp = makeActionBtn(ctx, "Fim ◀", "#1E293B") { setManualStartLast() }
        val btnNextWp = makeActionBtn(ctx, "▶", "#1E293B") { stepManualStartWp(1) }
        startRow.addView(btnPrevWp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f).apply { rightMargin = dp(3) })
        startRow.addView(btnFirstWp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { rightMargin = dp(3) })
        startRow.addView(btnLastWp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f).apply { rightMargin = dp(3) })
        startRow.addView(btnNextWp, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.8f))
        col.addView(startRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(3) })

        wpStartInfoTv = TextView(ctx).apply {
            text = "Início: Automático (mais próximo)"
            textSize = 10f
            setTextColor(Color.parseColor("#94A3B8"))
            gravity = Gravity.CENTER
        }
        col.addView(wpStartInfoTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        wpToggleBtn = makeActionBtn(ctx, "Waypoints: OFF") { toggleWaypointsAction() }
        col.addView(wpToggleBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })

        // v104: Módulo de Pesca Automática no HUD
        val fishRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        fishingToggleBtn = makeActionBtn(ctx, "🎣 Pesca: OFF", "#1E293B") { toggleFishingAction() }
        fishingWaterBtn = makeActionBtn(ctx, "🎯 Água", "#0369A1") {
            setStatusText("Toque na ÁGUA onde deseja pescar...")
            openCalibrationOverlay("fishingWater")
        }
        fishRow.addView(fishingToggleBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.5f).apply { rightMargin = dp(4) })
        fishRow.addView(fishingWaterBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.0f))
        col.addView(fishRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        return col
    }

    private fun buildCalibPanel(ctx: Context): View {
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        val title = TextView(ctx).apply {
            text = "CALIBRAÇÃO (SALVA C/ IMAGEM)"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
        }
        col.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(5) })

        calibButtons.clear()
        for ((key, label) in calibBaseLabels) {
            val btn = TextView(ctx).apply {
                text = label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#E2E8F0"))
                setPadding(dp(8), dp(6), dp(8), dp(6))
                background = makeBg(Color.argb(215, 30, 41, 59), 6, Color.argb(70, 148, 163, 184), 1)
                setOnClickListener { openCalibrationOverlay(key) }
            }
            calibButtons[key] = btn
            col.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(4) })
        }
        return col
    }

    // =========================================================================
    // AÇÕES DOS BOTÕES DO HUD NATIVO
    // =========================================================================

    private fun switchTab(tabName: String) {
        currentTab = tabName
        pasteJsonBox?.visibility = View.GONE
        setHudFocusable(false)
        for ((key, panel) in tabPanels) {
            panel.visibility = if (key == tabName) View.VISIBLE else View.GONE
        }
        for ((key, btn) in tabButtons) {
            val active = (key == tabName)
            btn.background = if (active) {
                makeBg(Color.argb(45, 56, 189, 248), 7, Color.argb(120, 56, 189, 248), 1)
            } else {
                null
            }
            val lbl = btn.getChildAt(1) as? TextView
            lbl?.setTextColor(if (active) Color.parseColor("#38BDF8") else Color.parseColor("#94A3B8"))
        }
    }

    private fun toggleOpacityAction() {
        isTranslucent = !isTranslucent
        hudCard?.background = makeBg(
            fillColor = Color.argb(if (isTranslucent) 178 else 240, 15, 20, 32),
            radiusDp = 10,
            strokeColor = Color.argb(120, 56, 189, 248),
            strokeWidthDp = 2
        )
    }

    private fun toggleMinimizeAction() {
        setMinimizedState(!isMinimized)
    }

    private fun setMinimizedState(minimized: Boolean) {
        setHudFocusable(false)
        val params = hudParams ?: return
        val view = hudRoot ?: return
        isMinimized = minimized
        bodyWrapView?.visibility = if (isMinimized) View.GONE else View.VISIBLE
        minBtnView?.text = if (isMinimized) "+" else "—"
        if (isMinimized) {
            if (params.height > dp(50)) expandedHeightPx = params.height
            params.height = dp(38)
        } else {
            val dm = resources.displayMetrics
            val fallback = dp(268).coerceAtMost((dm.heightPixels * 0.78f).toInt())
            params.height = if (expandedHeightPx > dp(50)) expandedHeightPx else fallback
        }
        val dm = resources.displayMetrics
        val maxY = (dm.heightPixels - params.height).coerceAtLeast(0)
        params.y = params.y.coerceIn(0, maxY)
        runCatching { windowManager.updateViewLayout(view, params) }
        if (isMinimized) ensureHudClearOfVitals()
        syncHudBoundsToEngine()
        view.post { syncHudBoundsToEngine() }
        mainHandler.postDelayed({ syncHudBoundsToEngine() }, 120L)
    }

    private fun changeGoal(delta: Int) {
        currentGoal = (currentGoal + delta).coerceIn(5, 5000)
        goalValTv?.text = "$currentGoal"
        progressTv?.text = "0 / $currentGoal"
    }

    private fun toggleHurAction() {
        val next = !engine.isAutoHurEnabled
        if (next) {
            syncComboPointsFromMagiaFallback()
            if (engine.hurButton.x <= 0f || engine.hurButton.y <= 0f) {
                setStatusText("Calibre Botão Hur (Aceleração) na aba Calib ou Magia!")
                return
            }
            autoUnpauseIfNeeded()
        }
        engine.setAutoHur(next)
        val bg = if (next) makeBg(Color.parseColor("#16A34A"), 5, Color.parseColor("#4ADE80"), 1)
        else makeBg(Color.parseColor("#334155"), 5, Color.argb(70, 148, 163, 184), 1)
        hurMiniBtn?.background = bg
        hurMainBtn?.background = if (next) makeBg(Color.parseColor("#16A34A"), 6, Color.parseColor("#4ADE80"), 1)
        else makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        hurMainBtn?.text = if (next) "Hur: ON" else "Hur: OFF"
        if (next) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
        refreshMasterSetupButtonUi()
    }

    private fun toggleAntiParalyzeAction() {
        val next = !engine.isAntiParalyzeEnabled
        if (next) {
            syncComboPointsFromMagiaFallback()
            if (engine.hurButton.x <= 0f || engine.hurButton.y <= 0f) {
                setStatusText("Calibre o Botão Hur (Aceleração) primeiro!")
                return
            }
            autoUnpauseIfNeeded()
        }
        engine.setAntiParalyze(next)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("anti_paralyze_on", next)
            .apply()
        antiParalyzeBtn?.text = if (next) "⚡ Anti-Paralyze: ON" else "⚡ Anti-Paralyze: OFF"
        antiParalyzeBtn?.background = if (next) {
            makeBg(Color.parseColor("#0284C7"), 6, Color.parseColor("#38BDF8"), 1)
        } else {
            makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        }
        if (next) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
        setStatusText(if (next) "⚡ Anti-Paralyze ON (usa Hur só ao andar)" else "Anti-Paralyze OFF")
    }

    private fun toggleAtkSAction() {
        val next = !engine.isAutoAtkSEnabled
        if (next) autoUnpauseIfNeeded()
        engine.setAutoAtkS(next)
        val bg = if (next) makeBg(Color.parseColor("#16A34A"), 5, Color.parseColor("#4ADE80"), 1)
        else makeBg(Color.parseColor("#334155"), 5, Color.argb(70, 148, 163, 184), 1)
        atksMiniBtn?.background = bg
        atksMainBtn?.background = if (next) makeBg(Color.parseColor("#16A34A"), 6, Color.parseColor("#4ADE80"), 1)
        else makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        atksMainBtn?.text = if (next) "AtkS: ON" else "AtkS: OFF"
        if (next) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
    }

    private fun syncComboPointsFromMagiaFallback() {
        val sAs = spellSlots.firstOrNull { it.key == "magia_1" }?.point
        val sDmg = spellSlots.firstOrNull { it.key == "magia_2" }?.point
        val sLeech = spellSlots.firstOrNull { it.key == "magia_3" }?.point
        val sHurSlot = spellSlots.firstOrNull { it.key == "magia_5" }
        val sHur = sHurSlot?.point
        if (engine.comboAtkSpeedButton.x <= 0f && sAs != null && sAs.x > 0f && sAs.y > 0f) {
            engine.comboAtkSpeedButton = PointF(sAs.x, sAs.y)
        }
        if (engine.comboDmgButton.x <= 0f && sDmg != null && sDmg.x > 0f && sDmg.y > 0f) {
            engine.comboDmgButton = PointF(sDmg.x, sDmg.y)
        }
        if (engine.comboLeechButton.x <= 0f && sLeech != null && sLeech.x > 0f && sLeech.y > 0f) {
            engine.comboLeechButton = PointF(sLeech.x, sLeech.y)
        }
        // v128: Sincronização bidirecional entre Botão Hur e Aceleração (magia_5)
        if (engine.hurButton.x <= 0f && sHur != null && sHur.x > 0f && sHur.y > 0f) {
            engine.hurButton = PointF(sHur.x, sHur.y)
        } else if (sHurSlot != null && sHurSlot.point.x <= 0f && engine.hurButton.x > 0f && engine.hurButton.y > 0f) {
            sHurSlot.point = PointF(engine.hurButton.x, engine.hurButton.y)
        }
        if (sHurSlot != null) {
            engine.hurDurationMs = sHurSlot.intervalSec.coerceIn(5, 300) * 1000L
        }
    }

    private fun toggleComboAtkAction() {
        val next = !engine.isComboAtkEnabled
        if (next) {
            syncComboPointsFromMagiaFallback()
            val hasAs = engine.comboAtkSpeedButton.x > 0f && engine.comboAtkSpeedButton.y > 0f
            val hasDmg = engine.comboDmgButton.x > 0f && engine.comboDmgButton.y > 0f
            val hasLeech = engine.comboLeechButton.x > 0f && engine.comboLeechButton.y > 0f
            if (!hasAs && !hasDmg && !hasLeech) {
                setStatusText("Calibre Adrenalina, Fúria Leve ou Sanguessuga na aba Calib ou Magia!")
                return
            }
            autoUnpauseIfNeeded()
        }
        engine.setComboAtk(next)
        comboAtkBtn?.background = if (next) makeBg(Color.parseColor("#7C3AED"), 6, Color.parseColor("#C084FC"), 1)
        else makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        comboAtkBtn?.text = if (next) "⚡ Combo Ataque: ON" else "⚡ Combo Ataque: OFF"
        if (next) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
    }

    private fun toggleAutoAtkAction() {
        val next = !engine.isAutoAtkEnabled
        if (next) autoUnpauseIfNeeded()
        engine.setAutoAtk(next)
        autoAtkBtn?.background = if (next) makeBg(Color.parseColor("#DC2626"), 6, Color.parseColor("#F87171"), 1)
        else makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        autoAtkBtn?.text = if (next) "⚔ Auto Atk: ON" else "⚔ Auto Atk: OFF"
        if (next) ensureLoopRunning(forceRestart = true) else stopLoopIfIdle()
        refreshMasterSetupButtonUi()
    }

    private fun syncPauseUi(paused: Boolean) {
        pauseMiniBtn?.text = if (paused) "▶" else "⏸"
        pauseMiniBtn?.setTextColor(if (paused) Color.parseColor("#0F172A") else Color.parseColor("#E2E8F0"))
        pauseMiniBtn?.background = if (paused) makeBg(Color.parseColor("#EAB308"), 5, Color.parseColor("#FDE047"), 1)
        else makeBg(Color.parseColor("#334155"), 5, Color.argb(70, 148, 163, 184), 1)

        pauseMainBtn?.text = if (paused) "▶ Retomar Bot" else "⏸ Pausar Bot"
        pauseMainBtn?.setTextColor(if (paused) Color.parseColor("#0F172A") else Color.parseColor("#E2E8F0"))
        pauseMainBtn?.background = if (paused) makeBg(Color.parseColor("#EAB308"), 6, Color.parseColor("#FDE047"), 1)
        else makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
    }

    private fun togglePauseAction() {
        val next = !engine.isPaused
        engine.setPaused(next)
        syncPauseUi(next)
        if (next) {
            isLoopActive = false
            nextAvailableTapTime = 0L
            isProcessingFrame.set(false)
            frameLockStartedAt = 0L
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.removeCallbacks(loopWatchdog)
            mainHandler.removeCallbacksAndMessages(tapToken)
            setStatusText("Bot Pausado")
        } else if (isAnyFeatureActive()) {
            isLoopActive = false
            ensureLoopRunning(forceRestart = true)
        }
    }

    private fun refreshCalibButtonsUi() {
        fun mark(key: String, calibrated: Boolean, hasImg: Boolean) {
            val btn = calibButtons[key] ?: return
            val base = calibBaseLabels[key] ?: key
            if (calibrated) {
                btn.text = if (hasImg) "$base ✓ 🖼" else "$base ✓"
                btn.background = makeBg(Color.argb(220, 21, 128, 61), 6, Color.parseColor("#4ADE80"), 1)
                btn.setTextColor(Color.WHITE)
            } else {
                btn.text = base
                btn.background = makeBg(Color.argb(215, 30, 41, 59), 6, Color.argb(70, 148, 163, 184), 1)
                btn.setTextColor(Color.parseColor("#E2E8F0"))
            }
        }
        mark("chaseBtn", engine.chaseButton.x > 0f, false)
        mark("attackBtn", engine.attackButton.x > 0f, engine.hasButtonTemplate("attackBtn"))
        mark("hurBtn", engine.hurButton.x > 0f, engine.hasButtonTemplate("hurBtn"))
        mark("atkSBtn", engine.atkSButton.x > 0f, engine.hasButtonTemplate("atkSBtn"))
        mark("comboAtkSpeedBtn", engine.comboAtkSpeedButton.x > 0f, false)
        mark("comboDmgBtn", engine.comboDmgButton.x > 0f, false)
        mark("comboLeechBtn", engine.comboLeechButton.x > 0f, false)
        mark("healSpellBtn", engine.healSpellButton.x > 0f, engine.hasButtonTemplate("healSpellBtn"))
        mark("hpPotBtn", engine.hpPotButton.x > 0f, engine.hasButtonTemplate("hpPotBtn"))
        mark("mpPotBtn", engine.mpPotButton.x > 0f, engine.hasButtonTemplate("mpPotBtn"))
        mark("touchpadCenter", engine.touchpadCenter.x > 0f, false)
        mark("minimapCenter", engine.minimapCenter.x > 0f, false)
    }

    // =========================================================================
    // WAYPOINTS (HUNTS) NA ABA CAVE
    // =========================================================================

    private fun renderWpPreview() {
        captureWpBtn?.text = "📍 +1 (${draftWaypoints.size})"
        if (isRecordingRoute) {
            recordRouteBtn?.text = "⏹ Parar (${draftWaypoints.size})"
            recMiniBtn?.text = "⏹ ${draftWaypoints.size}"
        }
        if (draftWaypoints.isEmpty()) {
            wpPreviewTv?.text = "Ligue 📐 Guia do Mapa, encaixe o Mapa dentro, desligue o Guia e toque em ⏺ Gravar Rota."
        } else {
            val ordered = if (wpReverse && !engine.waypointPingPong) draftWaypoints.asReversed() else draftWaypoints
            val modePrefix = if (wpReverse && !engine.waypointPingPong) "↺ " else ""
            val labels = ordered.mapIndexed { idx, obj ->
                if (obj.optBoolean("isGlobalCoord", false)) {
                    "(${obj.optInt("wx")},${obj.optInt("wy")})"
                } else {
                    "WP${idx + 1}"
                }
            }.joinToString(" → ")
            wpPreviewTv?.text = "$modePrefix${draftWaypoints.size} pts: $labels"
        }
    }

    private fun huntKeysList(): List<String> {
        val list = mutableListOf<String>()
        val it = savedHunts.keys()
        while (it.hasNext()) list.add(it.next())
        return list
    }

    private fun refreshHuntsSpinner(selectedName: String, loadIntoDraft: Boolean = false) {
        val sp = huntSpinner ?: return
        val keys = huntKeysList()
        val display = mutableListOf("-- Nova Hunt --")
        for (name in keys) {
            val arr = savedHunts.optJSONArray(name)
            var count = 0
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i); if (o != null && (o.optBoolean("isGlobalCoord", false) || o.optString("tpl", "").isNotEmpty())) count++
                }
            }
            display.add("$name ($count pts)")
        }
        suppressSpinnerEvent = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, display).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        sp.adapter = adapter
        val selIdx = (if (selectedName.isNotEmpty()) keys.indexOf(selectedName) + 1 else 0).coerceAtLeast(0)
        lastSelectedSpinnerPos = selIdx
        sp.setSelection(selIdx, false)
        if (loadIntoDraft && selIdx > 0) {
            onSelectHuntIndex(selIdx)
        }
        mainHandler.postDelayed({ suppressSpinnerEvent = false }, 250L)
    }

    private fun onSelectHuntIndex(pos: Int) {
        val keys = huntKeysList()
        draftWaypoints.clear()
        if (pos in 1..keys.size) {
            val name = keys[pos - 1]
            val arr = savedHunts.optJSONArray(name)
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i)
                    if (obj != null && (obj.optBoolean("isGlobalCoord", false) || obj.optString("tpl", "").isNotEmpty())) {
                        draftWaypoints.add(obj)
                    }
                }
            }
            engine.setKnownStartPosition(0f, 0f, false)
            huntNameEdit?.setText(name)
            setStatusText("Hunt \"$name\" carregada")
        } else {
            huntNameEdit?.setText("")
        }
        // v107: Limpa automaticamente Hunts antigas que tinham pontos corrompidos/duplicados (ex.: 229 pts -> ~12 pts)
        if (draftWaypoints.size >= 3 && draftWaypoints.all { it.optBoolean("isGlobalCoord", false) }) {
            val raw = draftWaypoints.map { intArrayOf(it.optInt("wx"), it.optInt("wy"), it.optInt("wz")) }
            val clean = sanitizeGlobalCoords(raw)
            if (clean.size >= 2 && clean.size < raw.size) {
                draftWaypoints.clear()
                for ((i, p) in clean.withIndex()) {
                    draftWaypoints.add(JSONObject().apply {
                        put("wx", p[0])
                        put("wy", p[1])
                        put("wz", p[2])
                        put("hasCoords", true)
                        put("isGlobalCoord", true)
                        put("label", "WP #${i + 1}")
                    })
                }
            }
        }
        wpStartManual = false
        wpStartIndex = 0
        wpStartDir = 1
        pasteJsonBox?.visibility = View.GONE
        updateStartWpLabel()
        renderWpPreview()
    }

    private fun saveCurrentHuntAction() {
        setHudFocusable(false)
        huntNameEdit?.clearFocus()
        if (draftWaypoints.isEmpty()) {
            setStatusText("Salve ao menos 1 posição!")
            return
        }
        val rawName = huntNameEdit?.text?.toString()?.trim().orEmpty()
        val name = if (rawName.isNotEmpty()) {
            rawName
        } else {
            var n = 1
            while (savedHunts.has("Hunt $n")) n++
            "Hunt $n"
        }
        // v100: remove pontos idênticos consecutivos gravados durante o combate
        val arr = JSONArray()
        var lastKey = ""
        for (obj in draftWaypoints) {
            if (obj.optBoolean("isGlobalCoord", false)) {
                val key = "${obj.optInt("wx")},${obj.optInt("wy")},${obj.optInt("wz")}"
                if (key == lastKey) continue
                lastKey = key
            }
            arr.put(obj)
        }
        savedHunts.put(name, arr)
        persistHunts()
        refreshHuntsSpinner(name)
        setStatusText("Hunt $name salva!")
    }

    private fun deleteCurrentHunt() {
        val pos = huntSpinner?.selectedItemPosition ?: 0
        val keys = huntKeysList()
        if (pos !in 1..keys.size) return
        val name = keys[pos - 1]
        savedHunts.remove(name)
        persistHunts()
        draftWaypoints.clear()
        huntNameEdit?.setText("")
        renderWpPreview()
        refreshHuntsSpinner("")
        setStatusText("Hunt removida")
    }

    private fun wpModeLabel(): String = when {
        engine.waypointPingPong -> "Rota: Vai-e-Volta ⇄"
        wpReverse -> "Rota: Loop inverso ↺"
        else -> "Rota: Loop ↻"
    }

    private fun removeMapGuideOverlay() {
        mapGuideView?.let { runCatching { windowManager.removeView(it) } }
        mapGuideView = null
        mapGuideBtn?.text = "📐 Guia do Mapa: OFF"
        mapGuideBtn?.background = makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
    }

    private fun toggleMapGuideAction() {
        if (mapGuideView != null) {
            removeMapGuideOverlay()
            setStatusText("Guia do Mapa oculto")
            return
        }
        val dm = resources.displayMetrics
        val rect = engine.getFixedMapaCanvas(dm.widthPixels, dm.heightPixels)
        val ww = (rect.winRight - rect.winLeft).coerceAtLeast(dp(120))
        val wh = (rect.winBottom - rect.winTop).coerceAtLeast(dp(140))

        val guideBox = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(Color.argb(28, 34, 197, 94))
                cornerRadius = dp(6).toFloat()
                setStroke(dp(3), Color.parseColor("#22C55E"), dp(8).toFloat(), dp(5).toFloat())
            }
        }

        val topLbl = TextView(this).apply {
            text = "📐 ENCAIXE O MAPA AQUI"
            textSize = 10f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#4ADE80"))
            gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(170, 15, 23, 42))
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        guideBox.addView(
            topLbl,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(4)
            }
        )

        // Marcação amarela indicando onde devem ficar os números brancos (X,Y,Z)
        val coordHintW = ((rect.cRight - rect.cLeft) * 0.43f).toInt().coerceAtLeast(dp(56))
        val coordHintH = ((rect.cBot - rect.cTop) * 0.095f).toInt().coerceAtLeast(dp(16))
        val coordBox = TextView(this).apply {
            text = "X,Y,Z"
            textSize = 8f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#FACC15"))
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.argb(40, 250, 204, 21))
                setStroke(dp(1), Color.parseColor("#FACC15"))
            }
        }
        val coordMarginRight = (rect.winRight - rect.cRight).coerceAtLeast(dp(4))
        val coordMarginBot = (rect.winBottom - rect.cBot).coerceAtLeast(dp(18))
        guideBox.addView(
            coordBox,
            FrameLayout.LayoutParams(coordHintW, coordHintH, Gravity.BOTTOM or Gravity.END).apply {
                marginEnd = coordMarginRight
                bottomMargin = coordMarginBot
            }
        )

        val params = WindowManager.LayoutParams(
            ww,
            wh,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = rect.winLeft
            y = rect.winTop
        }

        mapGuideView = guideBox
        runCatching { windowManager.addView(guideBox, params) }
        mapGuideBtn?.text = "📐 Guia do Mapa: ON"
        mapGuideBtn?.background = makeBg(Color.parseColor("#16A34A"), 6, Color.parseColor("#4ADE80"), 1)
        setStatusText("Arraste o Mapa para dentro da moldura verde!")
    }

    // Alterna: Vai-e-Volta ⇄  →  Loop ↻ (1→N→1)  →  Loop inverso ↺ (N→1→N)  →  ...
    private fun toggleWaypointModeAction() {
        if (engine.waypointPingPong) {
            engine.waypointPingPong = false
            wpReverse = false
        } else if (!wpReverse) {
            wpReverse = true
        } else {
            wpReverse = false
            engine.waypointPingPong = true
        }
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean("wp_ping_pong", engine.waypointPingPong)
            .putBoolean("wp_reverse", wpReverse)
            .apply()
        wpModeBtn?.text = wpModeLabel()
        renderWpPreview()
        setStatusText(
            when {
                engine.waypointPingPong -> "Modo Vai-e-Volta (1↔N) ativo"
                wpReverse -> "Modo Loop inverso (N→1→N): religue os Waypoints"
                else -> "Modo Loop (1→N→1): religue os Waypoints"
            }
        )
    }

    private fun toggleWaypointsAction() {
        removeMapGuideOverlay()
        if (isRecordingRoute) {
            stopRouteRecording(autoSave = true)
            return
        }
        val next = !engine.isWaypointsEnabled
        if (next) {
            if (draftWaypoints.isEmpty()) {
                val spPos = huntSpinner?.selectedItemPosition ?: 0
                if (spPos > 0) {
                    onSelectHuntIndex(spPos)
                }
            }
            if (draftWaypoints.isEmpty()) {
                setStatusText("Selecione ou crie uma Hunt!")
                return
            }
            val list = mutableListOf<BestiaryEngine.MinimapWaypoint>()
            for (i in draftWaypoints.indices) {
                val obj = draftWaypoints[i]
                val label = obj.optString("label", "WP #${i + 1}")
                if (obj.optBoolean("isGlobalCoord", false)) {
                    val wx = obj.optDouble("wx", 0.0).toFloat()
                    val wy = obj.optDouble("wy", 0.0).toFloat()
                    val wz = obj.optInt("wz", 0)
                    list.add(BestiaryEngine.MinimapWaypoint(label, IntArray(0), wx, wy, true, wz, true))
                } else {
                    val parts = obj.optString("tpl", "").split(",")
                    if (parts.size == 144) {
                        val arr = IntArray(144) { idx -> parts[idx].toInt() }
                        val hasCoords = obj.optBoolean("hasCoords", false)
                        val wx = obj.optDouble("wx", 0.0).toFloat()
                        val wy = obj.optDouble("wy", 0.0).toFloat()
                        list.add(BestiaryEngine.MinimapWaypoint(label, arr, wx, wy, hasCoords, 0, false))
                    }
                }
            }
            if (list.isEmpty()) {
                setStatusText("Hunt antiga! Regrave com ⏺ Gravar Rota")
                return
            }
            if (wpReverse && !engine.waypointPingPong) list.reverse()
            autoUnpauseIfNeeded()
            engine.loadMinimapWaypoints(list)
            if (wpStartManual && list.isNotEmpty()) {
                val safeIdx = wpStartIndex.coerceIn(0, list.size - 1)
                engine.setStartWaypoint(safeIdx, wpStartDir)
            } else {
                engine.clearManualStartWaypoint()
            }
            engine.setWaypointsEnabled(true)
            wpToggleBtn?.text = "Waypoints: ON"
            wpToggleBtn?.background = makeBg(Color.parseColor("#16A34A"), 6, Color.parseColor("#4ADE80"), 1)
            setMinimizedState(true)
            ensureLoopRunning(forceRestart = true)
        } else {
            engine.setWaypointsEnabled(false)
            wpToggleBtn?.text = "Waypoints: OFF"
            wpToggleBtn?.background = makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
            stopLoopIfIdle()
        }
    }

    // =========================================================================
    // GRAVADOR AUTOMÁTICO DE ROTA v42 (Odometria de Tela + Minimapa Inteiro 12x12)
    // =========================================================================

    private fun startRouteRecording() {
        if (isRecordingRoute) return

        if (engine.isWaypointsEnabled) {
            engine.setWaypointsEnabled(false)
            wpToggleBtn?.text = "Waypoints: OFF"
            wpToggleBtn?.background = makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        }
        if (engine.isAutoAtkEnabled) {
            engine.setAutoAtk(false)
            autoAtkBtn?.text = "⚔ Auto Atk: OFF"
            autoAtkBtn?.background = makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
        }
        if (engine.isRunning) {
            engine.stop()
            bestiaryCheck?.isChecked = false
        }

        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        mainHandler.removeCallbacksAndMessages(tapToken)

        draftWaypoints.clear()
        recCrumbs.clear()
        lastRecOdomGrid = null
        recPosX = 0f
        recPosY = 0f
        lastSavedRecX = 0f
        lastSavedRecY = 0f
        lastSavedRecZ = -1
        lastSavedFull12 = null
        lastRecFull12 = null
        hasPrevRecDir = false
        prevRecDirX = 0f
        prevRecDirY = 0f
        engine.setKnownStartPosition(0f, 0f, false)
        recordLoopIntervalMs = 260L
        removeMapGuideOverlay()
        pasteJsonBox?.visibility = View.GONE
        isRecordingRoute = true

        recordRouteBtn?.text = "⏹ Parar (0)"
        recordRouteBtn?.background = makeBg(Color.parseColor("#D97706"), 6, Color.parseColor("#FBBF24"), 1)
        recMiniBtn?.text = "⏹ 0"
        recMiniBtn?.visibility = View.VISIBLE
        renderWpPreview()
        setStatusText("⏺ Gravando rota... Ande pelo mapa!")

        // Minimiza o HUD para liberar a tela inteira enquanto você anda
        setMinimizedState(true)

        mainHandler.removeCallbacks(recordLoop)
        mainHandler.postDelayed(recordLoop, 400L)
    }

    private fun stopRouteRecording(autoSave: Boolean) {
        if (!isRecordingRoute) return
        isRecordingRoute = false
        mainHandler.removeCallbacks(recordLoop)

        recMiniBtn?.visibility = View.GONE
        recordRouteBtn?.text = "⏺ Gravar Rota"
        recordRouteBtn?.background = makeBg(Color.parseColor("#B91C1C"), 6, Color.argb(90, 248, 113, 113), 1)

        if (autoSave) {
            setStatusText("Finalizando e salvando rota...")
            captureFinalRecordedPointAndSave(1)
        } else {
            lastRecOdomGrid = null
            setMinimizedState(false)
            switchTab("cave")
            renderWpPreview()
            setStatusText("Gravação cancelada")
        }
    }

    private fun captureRouteTick() {
        if (!isRecordingRoute || isCalibrating) return
        if (!isProcessingFrame.compareAndSet(false, true)) {
            mainHandler.postDelayed(recordLoop, 180L)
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
                                var savedObj: JSONObject? = null
                                var statusHint: String? = null
                                try {
                                    if (isRecordingRoute) {
                                        val resolved = engine.resolveMapaAndCoords(swBitmap, applyTemporalFilter = false)
                                        if (resolved == null) {
                                            statusHint = "(OCR:${engine.lastOcrRawDebug.take(10)})"
                                        } else {
                                            val coord = resolved.second
                                            run {
                                                synchronized(recCrumbs) {
                                                    val lc = recCrumbs.lastOrNull()
                                                    if (lc == null || lc[0] != coord.x.toFloat() || lc[1] != coord.y.toFloat() || lc[2] != coord.z.toFloat()) {
                                                        recCrumbs.add(floatArrayOf(coord.x.toFloat(), coord.y.toFloat(), coord.z.toFloat()))
                                                    }
                                                }
                                                val isFirst = draftWaypoints.isEmpty()
                                                val dx = coord.x - lastSavedRecX
                                                val dy = coord.y - lastSavedRecY
                                                val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                                                val floorChanged = !isFirst && lastSavedRecZ >= 0 && coord.z != lastSavedRecZ

                                                var turnedCorner = false
                                                if (!isFirst && dist >= 2.0f) {
                                                    val ux = dx / dist
                                                    val uy = dy / dist
                                                    if (hasPrevRecDir) {
                                                        val dot = ux * prevRecDirX + uy * prevRecDirY
                                                        if (dot < 0.50f) turnedCorner = true
                                                    }
                                                }

                                                // Salva o 1º ponto, a cada 1 SQM, em curvas ou ao mudar de andar!
                                                if (isFirst || floorChanged || dist >= 1.0f) {
                                                    if (!isFirst && dist >= 1.5f) {
                                                        prevRecDirX = dx / dist
                                                        prevRecDirY = dy / dist
                                                        hasPrevRecDir = true
                                                    }
                                                    recPosX = coord.x.toFloat()
                                                    recPosY = coord.y.toFloat()
                                                    lastSavedRecX = coord.x.toFloat()
                                                    lastSavedRecY = coord.y.toFloat()
                                                    lastSavedRecZ = coord.z
                                                    savedObj = JSONObject().apply {
                                                        put("wx", coord.x)
                                                        put("wy", coord.y)
                                                        put("wz", coord.z)
                                                        put("hasCoords", true)
                                                        put("isGlobalCoord", true)
                                                    }
                                                } else {
                                                    statusHint = "⏺ (${coord.x},${coord.y},${coord.z}) · ${draftWaypoints.size} pts"
                                                }
                                            }
                                        }
                                    }
                                } catch (t: Throwable) {
                                    statusHint = "(E:${t.javaClass.simpleName.take(8)})"
                                } finally {
                                    swBitmap.recycle()
                                    isProcessingFrame.set(false)
                                    val newPoint = savedObj
                                    val hint = statusHint
                                    mainHandler.post {
                                        if (newPoint != null && isRecordingRoute) {
                                            val idx = draftWaypoints.size + 1
                                            newPoint.put("label", "WP #$idx")
                                            draftWaypoints.add(newPoint)
                                            renderWpPreview()
                                            setStatusText("⏺ Salvo WP #$idx (${newPoint.optInt("wx")},${newPoint.optInt("wy")})")
                                        } else if (hint != null && isRecordingRoute) {
                                            setStatusText(hint)
                                            recMiniBtn?.text = "⏹ ${draftWaypoints.size} $hint"
                                        }
                                        if (isRecordingRoute && !isCalibrating) {
                                            mainHandler.postDelayed(recordLoop, recordLoopIntervalMs)
                                        }
                                    }
                                }
                            }
                            return
                        }
                    }
                    isProcessingFrame.set(false)
                    if (isRecordingRoute && !isCalibrating) {
                        mainHandler.postDelayed(recordLoop, recordLoopIntervalMs)
                    }
                }

                override fun onFailure(errorCode: Int) {
                    isProcessingFrame.set(false)
                    if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                        recordLoopIntervalMs = (recordLoopIntervalMs + 100L).coerceAtMost(950L)
                    } else if (isRecordingRoute) {
                        recMiniBtn?.text = "⏹ ${draftWaypoints.size} (cap:$errorCode)"
                    }
                    if (isRecordingRoute && !isCalibrating) {
                        mainHandler.postDelayed(recordLoop, recordLoopIntervalMs.coerceAtLeast(450L))
                    }
                }
            }
        )
    }

    private fun captureFinalRecordedPointAndSave(attempt: Int) {
        val delayMs = if (attempt == 1) 250L else 550L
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
                                workerExecutor.execute {
                                    var finalObj: JSONObject? = null
                                    try {
                                        val coord = engine.resolveMapaAndCoords(swBitmap, applyTemporalFilter = false)?.second
                                        if (coord != null) {
                                            val dist = hypot(
                                                (coord.x - lastSavedRecX).toDouble(),
                                                (coord.y - lastSavedRecY).toDouble()
                                            ).toFloat()
                                            if (draftWaypoints.isEmpty() || dist >= 1.0f || coord.z != lastSavedRecZ) {
                                                recPosX = coord.x.toFloat()
                                                recPosY = coord.y.toFloat()
                                                lastSavedRecX = coord.x.toFloat()
                                                lastSavedRecY = coord.y.toFloat()
                                                lastSavedRecZ = coord.z
                                                finalObj = JSONObject().apply {
                                                    put("wx", coord.x)
                                                    put("wy", coord.y)
                                                    put("wz", coord.z)
                                                    put("hasCoords", true)
                                                    put("isGlobalCoord", true)
                                                }
                                            }
                                        }
                                    } finally {
                                        swBitmap.recycle()
                                        val pt = finalObj
                                        mainHandler.post {
                                            if (pt != null) {
                                                val idx = draftWaypoints.size + 1
                                                pt.put("label", "WP #$idx")
                                                draftWaypoints.add(pt)
                                            }
                                            finishAutoSaveRecordedRoute()
                                        }
                                    }
                                }
                                return
                            }
                        }
                        finishAutoSaveRecordedRoute()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (attempt < 2) {
                            captureFinalRecordedPointAndSave(attempt + 1)
                        } else {
                            finishAutoSaveRecordedRoute()
                        }
                    }
                }
            )
        }, delayMs)
    }

    private fun repairAxisInt(v: Int, ref: Int, maxStep: Int = 6): Int {
        if (kotlin.math.abs(v - ref) <= maxStep) return v
        val rs = ref.toString()
        val vs = v.toString()
        if (vs.length < rs.length) {
            val candHead = (rs.substring(0, rs.length - vs.length) + vs).toIntOrNull()
            if (candHead != null && kotlin.math.abs(candHead - ref) <= maxStep) return candHead
            val candTail = (vs + rs.substring(vs.length)).toIntOrNull()
            if (candTail != null && kotlin.math.abs(candTail - ref) <= maxStep) return candTail
        } else if (vs.length > rs.length) {
            val cand = vs.substring(vs.length - rs.length).toIntOrNull()
            if (cand != null && kotlin.math.abs(cand - ref) <= maxStep) return cand
        } else if (vs.length == rs.length && vs.length >= 3 && kotlin.math.abs(v - ref) >= 15) {
            // v125: Repara erro isolado de dezena no OCR (ex.: 106 -> 146/156, 421 -> 442)
            if (vs.substring(0, vs.length - 2) == rs.substring(0, rs.length - 2)) {
                val tv = vs[vs.length - 2].digitToIntOrNull()
                val tr = rs[rs.length - 2].digitToIntOrNull()
                val uv = vs[vs.length - 1].digitToIntOrNull()
                if (tv != null && tr != null && uv != null && kotlin.math.abs(tv - tr) >= 2) {
                    val refTens = ref / 10
                    var bestC = v
                    var bestD = Int.MAX_VALUE
                    for (dt in -1..1) {
                        val cand = (refTens + dt) * 10 + uv
                        val d = kotlin.math.abs(cand - ref)
                        if (cand >= 0 && d <= 5 && d < bestD) {
                            bestD = d
                            bestC = cand
                        }
                    }
                    if (bestD <= 5) return bestC
                }
            }
        }
        return v
    }

    /**
     * v107 (portado da v2.1 do PC): Limpa a rota gravada ou carregada sem inventar SQMs e sem explodir para 200+ pts!
     * 1) Repara dígitos perdidos do OCR (ex.: 101 -> 10) e descarta picos absurdos (> 14 tiles na mesma reta).
     * 2) Remove piscadas de andar Z e pontos duplicados.
     * 3) Comprime pontos estritamente colineares (mantém início, todas as curvas reais, escadas e fim).
     */
    private fun sanitizeGlobalCoords(raw: List<IntArray>): List<IntArray> {
        if (raw.size <= 1) return raw
        // v126: Removido o pré-passo por mediana global (ele distorcia rotas largas de 40+ tiles como 144 -> 101!).
        // Mantém 100% da caminhada real intacta e descarta/repara apenas picos isolados entre vizinhos imediatos!
        val workRaw = raw.map { intArrayOf(it[0], it[1], it[2]) }

        val repaired = mutableListOf<IntArray>()
        for (idx in workRaw.indices) {
            val p = workRaw[idx]
            var x = p[0]
            var y = p[1]
            val z = p[2]
            if (repaired.isNotEmpty() && repaired.last()[2] == z) {
                val prev = repaired.last()
                val origX = x
                val origY = y
                if (kotlin.math.abs(origY - prev[1]) <= 8) x = repairAxisInt(origX, prev[0], 6)
                if (kotlin.math.abs(origX - prev[0]) <= 8) y = repairAxisInt(origY, prev[1], 6)
                val jump = kotlin.math.max(kotlin.math.abs(x - prev[0]), kotlin.math.abs(y - prev[1]))
                if (jump > 14) {
                    val singleAxisGlitch =
                        (kotlin.math.abs(y - prev[1]) <= 6 && kotlin.math.abs(x - prev[0]) in 15..65) ||
                        (kotlin.math.abs(x - prev[0]) <= 6 && kotlin.math.abs(y - prev[1]) in 15..65)
                    if (singleAxisGlitch) continue
                    // v125: Teleporte real exige >= 2 pontos seguintes na nova região (ou 1 se no fim da rota)
                    var conf = 0
                    for (la in 1..2) {
                        if (idx + la < workRaw.size) {
                            val nxt = workRaw[idx + la]
                            if (nxt[2] == z &&
                                kotlin.math.max(kotlin.math.abs(nxt[0] - x), kotlin.math.abs(nxt[1] - y)) <= 14
                            ) {
                                conf++
                            }
                        }
                    }
                    val needConf = if (idx + 2 < workRaw.size) 2 else 1
                    if (conf < needConf) continue
                }
            }
            repaired.add(intArrayOf(x, y, z))
        }
        if (repaired.size <= 1) return repaired

        // Remove piscadas isoladas de andar Z
        val floorClean = mutableListOf<IntArray>()
        for (i in repaired.indices) {
            val cur = repaired[i]
            if (i > 0 && i < repaired.size - 1 && repaired[i - 1][2] == repaired[i + 1][2] && cur[2] != repaired[i - 1][2]) {
                continue
            }
            floorClean.add(cur)
        }

        // Remove duplicados consecutivos
        val dedup = mutableListOf<IntArray>()
        for (p in floorClean) {
            if (dedup.isEmpty() || dedup.last()[0] != p[0] || dedup.last()[1] != p[1] || dedup.last()[2] != p[2]) {
                dedup.add(p)
            }
        }
        if (dedup.size <= 2) return dedup

        // Comprime apenas pontos estritamente colineares (NUNCA inventa esquinas artificiais nem subdivide em 1 SQM!)
        val compressed = mutableListOf<IntArray>()
        compressed.add(dedup[0])
        for (i in 1 until dedup.size - 1) {
            val a = compressed.last()
            val b = dedup[i]
            val c = dedup[i + 1]
            if (a[2] == b[2] && b[2] == c[2]) {
                val dAb = kotlin.math.max(kotlin.math.abs(b[0] - a[0]), kotlin.math.abs(b[1] - a[1]))
                val dBc = kotlin.math.max(kotlin.math.abs(c[0] - b[0]), kotlin.math.abs(c[1] - b[1]))
                if (dAb <= 14 && dBc <= 14) {
                    val sameX = (a[0] == b[0] && b[0] == c[0]) && ((b[1] - a[1]) * (c[1] - b[1]) > 0)
                    val sameY = (a[1] == b[1] && b[1] == c[1]) && ((b[0] - a[0]) * (c[0] - b[0]) > 0)
                    if (sameX || sameY) continue
                }
            }
            compressed.add(b)
        }
        compressed.add(dedup.last())

        // v110: Remove idas-e-voltas falsas (picos >14 SQMs OU micro-voltas de 1-2 SQMs no meio de diagonais!)
        val work = compressed.toMutableList()
        var cleanedPass = true
        while (cleanedPass && work.size >= 3) {
            cleanedPass = false
            var i = 1
            while (i < work.size - 1) {
                val p0 = work[i - 1]
                val p1 = work[i]
                val p2 = work[i + 1]
                if (p0[2] == p1[2] && p1[2] == p2[2]) {
                    val d01 = kotlin.math.max(kotlin.math.abs(p1[0] - p0[0]), kotlin.math.abs(p1[1] - p0[1]))
                    val d12 = kotlin.math.max(kotlin.math.abs(p2[0] - p1[0]), kotlin.math.abs(p2[1] - p1[1]))
                    val d02 = kotlin.math.max(kotlin.math.abs(p2[0] - p0[0]), kotlin.math.abs(p2[1] - p0[1]))
                    // v118: Nunca apagar pontos de entrada/saída de portal real (salto > 14)!
                    if (d01 > 14 || d12 > 14) {
                        i++
                        continue
                    }
                    // Caso 1: A -> B -> A (excursão absurda >14 ou micro-volta de 1-2 tiles)
                    if (p0[0] == p2[0] && p0[1] == p2[1] && (d01 > 14 || d01 <= 2)) {
                        work.removeAt(i + 1)
                        work.removeAt(i)
                        cleanedPass = true
                        continue
                    }
                    // Caso 2 (v111): Só remove micro-recuo se p2 voltar EXATAMENTE no mesmo eixo oposto (nunca apaga pontos diagonais reais!)
                    val v01x = p1[0] - p0[0]
                    val v01y = p1[1] - p0[1]
                    val v12x = p2[0] - p1[0]
                    val v12y = p2[1] - p1[1]
                    val isPureBacktrack = ((v01x == 0 && v12x == 0 && v01y * v12y < 0) ||
                        (v01y == 0 && v12y == 0 && v01x * v12x < 0))
                    if (d01 <= 2 && d02 <= 2 && isPureBacktrack) {
                        work.removeAt(i)
                        cleanedPass = true
                        continue
                    }
                    // Caso 3: Colinearidade após remoção anterior
                    val sameX = (p0[0] == p1[0] && p1[0] == p2[0]) && ((p1[1] - p0[1]) * (p2[1] - p1[1]) > 0)
                    val sameY = (p0[1] == p1[1] && p1[1] == p2[1]) && ((p1[0] - p0[0]) * (p2[0] - p1[0]) > 0)
                    if (sameX || sameY) {
                        work.removeAt(i)
                        cleanedPass = true
                        continue
                    }
                    // Caso 4 (v116): Remove pico isolado de 1 tile contra o sentido da rota
                    // (ex.: (110,968) -> (109,971) -> (109,970) -> (105,971): remove (109,970)!)
                    if (i + 2 < work.size) {
                        val p3 = work[i + 2]
                        if (p2[2] == p3[2]) {
                            val step12Man = kotlin.math.abs(p2[0] - p1[0]) + kotlin.math.abs(p2[1] - p1[1])
                            val oppX = (p1[0] - p0[0]) * (p2[0] - p1[0]) < 0 && (p3[0] - p2[0]) * (p2[0] - p1[0]) < 0
                            val oppY = (p1[1] - p0[1]) * (p2[1] - p1[1]) < 0 && (p3[1] - p2[1]) * (p2[1] - p1[1]) < 0
                            if (step12Man == 1 && (oppX || oppY)) {
                                work.removeAt(i + 1)
                                cleanedPass = true
                                continue
                            }
                        }
                    }
                }
                i++
            }
        }
        return work
    }

    private fun rebuildRouteFromCrumbs() {
        try {
            val crumbs: MutableList<IntArray> = synchronized(recCrumbs) {
                recCrumbs.map { intArrayOf(it[0].toInt(), it[1].toInt(), it[2].toInt()) }.toMutableList()
            }
            if (crumbs.size < 2) return
            if (draftWaypoints.any { !it.optBoolean("isGlobalCoord", false) }) return

            val lastDraft = draftWaypoints.lastOrNull()
            if (lastDraft != null) {
                val lx = lastDraft.optInt("wx")
                val ly = lastDraft.optInt("wy")
                val lz = lastDraft.optInt("wz")
                val c = crumbs.last()
                if (c[0] != lx || c[1] != ly || c[2] != lz) crumbs.add(intArrayOf(lx, ly, lz))
            }

            val clean = sanitizeGlobalCoords(crumbs)
            if (clean.size < 2) return

            draftWaypoints.clear()
            for ((i, p) in clean.withIndex()) {
                draftWaypoints.add(JSONObject().apply {
                    put("wx", p[0])
                    put("wy", p[1])
                    put("wz", p[2])
                    put("hasCoords", true)
                    put("isGlobalCoord", true)
                    put("label", "WP #${i + 1}")
                })
            }
            wpStartManual = false
            wpStartIndex = 0
            wpStartDir = 1
            updateStartWpLabel()
            val endP = clean.last()
            recPosX = endP[0].toFloat()
            recPosY = endP[1].toFloat()
        } catch (_: Throwable) {
            // Se algo falhar, mantém os pontos já salvos pelo gravador
        }
    }

    private fun finishAutoSaveRecordedRoute() {
        rebuildRouteFromCrumbs()
        lastRecOdomGrid = null
        lastSavedFull12 = null
        hasPrevRecDir = false
        prevRecDirX = 0f
        prevRecDirY = 0f
        setMinimizedState(false)
        switchTab("cave")
        renderWpPreview()
        if (draftWaypoints.isNotEmpty()) {
            saveCurrentHuntAction()
            engine.setKnownStartPosition(recPosX, recPosY, true)
            setStatusText("Rota salva (${draftWaypoints.size} pts)! Pode ligar.")
        } else {
            engine.setKnownStartPosition(0f, 0f, false)
            setStatusText("Abra a janela Mapa antes de gravar!")
        }
    }

    private fun captureMinimapWaypointAction() {
        removeMapGuideOverlay()
        isCalibrating = true
        isLoopActive = false
        mainHandler.removeCallbacks(frameLoop)
        mainHandler.removeCallbacksAndMessages(tapToken)
        setStatusText("Lendo coordenada do Mapa...")
        captureMinimapWaypointWithRetry(1)
    }

    private fun captureMinimapWaypointWithRetry(attempt: Int) {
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
                                val coord = engine.resolveMapaAndCoords(swBitmap, applyTemporalFilter = false)?.second
                                swBitmap.recycle()
                                if (coord != null) {
                                    val idx = draftWaypoints.size + 1
                                    val obj = JSONObject()
                                    obj.put("label", "WP #$idx")
                                    obj.put("wx", coord.x)
                                    obj.put("wy", coord.y)
                                    obj.put("wz", coord.z)
                                    obj.put("hasCoords", true)
                                    obj.put("isGlobalCoord", true)
                                    draftWaypoints.add(obj)
                                    renderWpPreview()
                                    setStatusText("WP #$idx (${coord.x},${coord.y},${coord.z}) salvo ✓")
                                    finishCalibrationAndResume()
                                    return
                                }
                            }
                        }
                        setStatusText("Abra a janela Mapa para salvar WP!")
                        finishCalibrationAndResume()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (attempt < 4) {
                            setStatusText("Lendo Mapa ($attempt/4)...")
                            captureMinimapWaypointWithRetry(attempt + 1)
                        } else {
                            setStatusText("Erro ao capturar Mapa ($errorCode)")
                            finishCalibrationAndResume()
                        }
                    }
                }
            )
        }, delayMs)
    }

    // =========================================================================
    // CALIBRAÇÃO + CAPTURA DE IMAGEM DE ÍCONE + LOOP DE FRAMES + TOQUES
    // =========================================================================

    private fun finishCalibrationAndResume() {
        isCalibrating = false
        if (engine.isFishingEnabled && engine.isPaused) {
            autoUnpauseIfNeeded()
        }
        if (isAnyFeatureActive()) {
            ensureLoopRunning(forceRestart = true)
        }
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
                            "comboAtkSpeedBtn" -> engine.comboAtkSpeedButton = pt
                            "comboDmgBtn" -> engine.comboDmgButton = pt
                            "comboLeechBtn" -> engine.comboLeechButton = pt
                            "healSpellBtn" -> engine.healSpellButton = pt
                            "hpPotBtn" -> engine.hpPotButton = pt
                            "mpPotBtn" -> engine.mpPotButton = pt
                            "touchpadCenter" -> engine.touchpadCenter = pt
                            "minimapCenter" -> engine.minimapCenter = pt
                            "fishingWater" -> engine.fishingWaterPoint = pt
                            else -> {
                                if (pointName.startsWith("spell_")) {
                                    val sKey = pointName.removePrefix("spell_")
                                    val slot = spellSlots.firstOrNull { it.key == sKey }
                                    if (slot != null) {
                                        slot.point = pt
                                        slot.inPreset = true
                                        saveSpellSlot(slot)
                                    }
                                }
                            }
                        }
                        if (!pointName.startsWith("spell_")) {
                            saveCalibration(pointName, pt)
                        }
                        runCatching { windowManager.removeView(v) }
                        calibrationView = null
                        refreshCalibButtonsUi()
                        if (pointName.startsWith("spell_")) {
                            val sKey = pointName.removePrefix("spell_")
                            val slot = spellSlots.firstOrNull { it.key == sKey }
                            // v125: Sempre sobrescreve e salva a NOVA posição calibrada da aba Magia no Combo Ataque!
                            when (sKey) {
                                "magia_1" -> {
                                    engine.comboAtkSpeedButton = PointF(pt.x, pt.y)
                                    saveCalibration("comboAtkSpeedBtn", pt)
                                }
                                "magia_2" -> {
                                    engine.comboDmgButton = PointF(pt.x, pt.y)
                                    saveCalibration("comboDmgBtn", pt)
                                }
                                "magia_3" -> {
                                    engine.comboLeechButton = PointF(pt.x, pt.y)
                                    saveCalibration("comboLeechBtn", pt)
                                }
                                "magia_5" -> {
                                    engine.hurButton = PointF(pt.x, pt.y)
                                    saveCalibration("hurBtn", pt)
                                }
                            }
                            refreshCalibButtonsUi()
                            syncCustomSpellsToEngine()
                            refreshMagiaPanelUi()
                            setStatusText("${slot?.label ?: "Magia"} calibrada ✓")
                            finishCalibrationAndResume()
                        } else if (pointName == "touchpadCenter" || pointName == "minimapCenter" || pointName == "chaseBtn" || pointName == "fishingWater" || pointName.startsWith("combo")) {
                            // v125: Se calibrou pelo Combo na aba Calib, espelha também na aba Magia!
                            val mirrorKey = when (pointName) {
                                "comboAtkSpeedBtn" -> "magia_1"
                                "comboDmgBtn" -> "magia_2"
                                "comboLeechBtn" -> "magia_3"
                                else -> null
                            }
                            if (mirrorKey != null) {
                                spellSlots.firstOrNull { it.key == mirrorKey }?.let { sl ->
                                    sl.point = PointF(pt.x, pt.y)
                                    saveSpellSlot(sl)
                                }
                                syncCustomSpellsToEngine()
                                refreshMagiaPanelUi()
                            }
                            setStatusText("${calibBaseLabels[pointName] ?: pointName} salvo!")
                            finishCalibrationAndResume()
                        } else {
                            // v128: Espelha Botão Hur calibrado na aba Calib para Aceleração (magia_5) na aba Magia!
                            if (pointName == "hurBtn") {
                                spellSlots.firstOrNull { it.key == "magia_5" }?.let { sl ->
                                    sl.point = PointF(pt.x, pt.y)
                                    sl.inPreset = true
                                    saveSpellSlot(sl)
                                }
                                syncCustomSpellsToEngine()
                                refreshMagiaPanelUi()
                            }
                            setStatusText("Salvando desenho de $pointName...")
                            captureAndSaveIconTemplate(pointName, pt, 1)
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
            val friendlyCalibName = if (pointName.startsWith("spell_")) {
                val sKey = pointName.removePrefix("spell_")
                spellSlots.firstOrNull { it.key == sKey }?.label ?: pointName
            } else {
                calibBaseLabels[pointName] ?: pointName
            }
            setStatusText("Toque em $friendlyCalibName na tela!")
        }
    }

    private fun captureAndSaveIconTemplate(pointName: String, pt: PointF, attempt: Int) {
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
                                    refreshCalibButtonsUi()
                                    setStatusText("${calibBaseLabels[pointName] ?: pointName} + imagem salvos!")
                                    finishCalibrationAndResume()
                                    return
                                }
                            }
                        }
                        setStatusText("$pointName salvo (sem imagem)")
                        finishCalibrationAndResume()
                    }

                    override fun onFailure(errorCode: Int) {
                        if (attempt < 4) {
                            setStatusText("Lendo imagem ($attempt/4)...")
                            captureAndSaveIconTemplate(pointName, pt, attempt + 1)
                        } else {
                            setStatusText("$pointName salvo (erro $errorCode)")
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

    private fun scheduleNextFrame(delayMs: Long) {
        if (isLoopActive && !isCalibrating && !isRecordingRoute && !engine.isPaused && isAnyFeatureActive()) {
            mainHandler.removeCallbacks(frameLoop)
            mainHandler.postDelayed(frameLoop, delayMs.coerceAtLeast(80L))
        }
    }

    private fun captureAndProcess() {
        if (isCalibrating || isRecordingRoute || engine.isPaused) return
        // v120: Atualiza a posição/tamanho real do HUD antes de cada captura (zero falso positivo com HUD aberto!)
        syncHudBoundsToEngine()
        val nowLock = System.currentTimeMillis()
        if (!isProcessingFrame.compareAndSet(false, true)) {
            // v123: Se o lock ficou preso > 4.5s (callback perdido pelo Android/HyperOS), libera automaticamente!
            if (frameLockStartedAt > 0L && (nowLock - frameLockStartedAt) > 4500L) {
                isProcessingFrame.set(false)
                frameLockStartedAt = 0L
                if (!isProcessingFrame.compareAndSet(false, true)) {
                    scheduleNextFrame(200L)
                    return
                }
            } else {
                scheduleNextFrame(150L)
                return
            }
        }
        frameLockStartedAt = nowLock

        // v141: Fast-path via MediaProjection com fallback automático para takeScreenshot()!
        // Se o MediaProjection devolver frame vazio (ex.: rotação ou tela estática), cai para takeScreenshot() sem nunca travar o bot.
        if (ScreenCaptureService.isActive && mpNullStreak < 3) {
            val mpBmp = ScreenCaptureService.captureLatestBitmap()
            if (mpBmp != null) {
                mpNullStreak = 0
                try {
                    workerExecutor.execute {
                        workerExecStartedAt = System.currentTimeMillis()
                        try {
                            if (!engine.isPaused && !isCalibrating && !isRecordingRoute) {
                                engine.processFrame(mpBmp)
                            }
                        } catch (_: Throwable) {
                        } finally {
                            runCatching { mpBmp.recycle() }
                            workerExecStartedAt = 0L
                            frameLockStartedAt = 0L
                            lastFrameDoneAt = System.currentTimeMillis()
                            isProcessingFrame.set(false)
                            mainHandler.post {
                                val fastDelay = when {
                                    engine.isFishingEnabled && engine.isFishingModalActive -> 85L
                                    engine.isWaypointsEnabled || engine.isAutoAtkEnabled || engine.hasMobSpellEnabled -> 110L
                                    else -> 160L
                                }
                                scheduleNextFrame(fastDelay)
                            }
                        }
                    }
                    return
                } catch (_: Throwable) {
                    runCatching { mpBmp.recycle() }
                    frameLockStartedAt = 0L
                    isProcessingFrame.set(false)
                }
            } else {
                mpNullStreak++
            }
        } else if (!ScreenCaptureService.isActive) {
            mpNullStreak = 0
        }

        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hwBitmap: Bitmap? = null
                        var swBitmap: Bitmap? = null
                        try {
                            hwBitmap = try {
                                Bitmap.wrapHardwareBuffer(
                                    screenshot.hardwareBuffer,
                                    screenshot.colorSpace
                                )
                            } finally {
                                runCatching { screenshot.hardwareBuffer.close() }
                            }
                            if (hwBitmap != null) {
                                swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            }
                        } catch (_: Throwable) {
                            runCatching { swBitmap?.recycle() }
                            swBitmap = null
                        } finally {
                            runCatching { hwBitmap?.recycle() }
                        }

                        val readyBitmap = swBitmap
                        if (readyBitmap != null) {
                            try {
                                workerExecutor.execute {
                                    workerExecStartedAt = System.currentTimeMillis()
                                    try {
                                        if (!engine.isPaused && !isCalibrating && !isRecordingRoute) {
                                            engine.processFrame(readyBitmap)
                                        }
                                    } catch (_: Throwable) {
                                        // Nunca deixa uma exceção de 1 frame derrubar o loop do bot!
                                    } finally {
                                        runCatching { readyBitmap.recycle() }
                                        workerExecStartedAt = 0L
                                        frameLockStartedAt = 0L
                                        lastFrameDoneAt = System.currentTimeMillis()
                                        isProcessingFrame.set(false)
                                        mainHandler.post {
                                            val delayMs = if (engine.isFishingEnabled && engine.isFishingModalActive) {
                                                fishingOkStreak++
                                                if (fishingOkStreak >= 4 && fishingCaptureIntervalMs > 110L) {
                                                    fishingCaptureIntervalMs = (fishingCaptureIntervalMs - 15L).coerceAtLeast(110L)
                                                    fishingOkStreak = 0
                                                }
                                                fishingCaptureIntervalMs
                                            } else if (engine.isFishingEnabled) {
                                                180L
                                            } else if (engine.isWaypointsEnabled) {
                                                waypointOkStreak++
                                                if (waypointOkStreak >= 6 && waypointCaptureIntervalMs > 190L) {
                                                    waypointCaptureIntervalMs = (waypointCaptureIntervalMs - 15L).coerceAtLeast(190L)
                                                    waypointOkStreak = 0
                                                }
                                                waypointCaptureIntervalMs
                                            } else if (engine.hasMobSpellEnabled || engine.isAutoAtkEnabled) {
                                                combatOkStreak++
                                                if (combatOkStreak >= 6 && combatCaptureIntervalMs > 180L) {
                                                    combatCaptureIntervalMs = (combatCaptureIntervalMs - 15L).coerceAtLeast(180L)
                                                    combatOkStreak = 0
                                                }
                                                combatCaptureIntervalMs
                                            } else {
                                                captureIntervalMs
                                            }
                                            scheduleNextFrame(delayMs)
                                        }
                                    }
                                }
                                return
                            } catch (_: Throwable) {
                                runCatching { readyBitmap.recycle() }
                            }
                        }

                        frameLockStartedAt = 0L
                        lastFrameDoneAt = System.currentTimeMillis()
                        isProcessingFrame.set(false)
                        scheduleNextFrame(captureIntervalMs)
                    }

                    override fun onFailure(errorCode: Int) {
                        frameLockStartedAt = 0L
                        lastFrameDoneAt = System.currentTimeMillis()
                        isProcessingFrame.set(false)
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                            if (engine.isFishingEnabled) {
                                fishingOkStreak = 0
                                fishingCaptureIntervalMs = (fishingCaptureIntervalMs + 45L).coerceAtMost(600L)
                            } else if (engine.isWaypointsEnabled) {
                                waypointOkStreak = 0
                                waypointCaptureIntervalMs = (waypointCaptureIntervalMs + 40L).coerceAtMost(520L)
                            } else if (engine.hasMobSpellEnabled || engine.isAutoAtkEnabled) {
                                combatOkStreak = 0
                                combatCaptureIntervalMs = (combatCaptureIntervalMs + 35L).coerceAtMost(450L)
                            } else {
                                captureIntervalMs = (captureIntervalMs + 100L).coerceAtMost(1050L)
                            }
                        }
                        val retryMs = if (engine.isFishingEnabled) {
                            fishingCaptureIntervalMs.coerceAtLeast(220L)
                        } else if (engine.isWaypointsEnabled) {
                            waypointCaptureIntervalMs.coerceAtLeast(240L)
                        } else if (engine.hasMobSpellEnabled || engine.isAutoAtkEnabled) {
                            combatCaptureIntervalMs.coerceAtLeast(220L)
                        } else {
                            captureIntervalMs.coerceAtLeast(450L)
                        }
                        scheduleNextFrame(retryMs)
                    }
                }
            )
        } catch (_: Throwable) {
            frameLockStartedAt = 0L
            isProcessingFrame.set(false)
            scheduleNextFrame(350L)
        }
    }

    private fun performTap(x: Float, y: Float, durationMs: Long = 60L) {
        if (engine.isPaused || isCalibrating) return
        if (!x.isFinite() || !y.isFinite()) return
        val dm = resources.displayMetrics
        val cx = x.coerceIn(1f, (dm.widthPixels - 2).coerceAtLeast(2).toFloat())
        val cy = y.coerceIn(1f, (dm.heightPixels - 2).coerceAtLeast(2).toFloat())
        val dur = durationMs.coerceIn(15L, 2500L)
        val now = System.currentTimeMillis()
        if (nextAvailableTapTime - now > 2500L) {
            nextAvailableTapTime = now
        }
        val delay = (nextAvailableTapTime - now).coerceIn(0L, 1200L)
        val gap = if (dur <= 35L) 20L else 45L
        nextAvailableTapTime = maxOf(now, nextAvailableTapTime) + dur + gap

        mainHandler.postAtTime({
            if (engine.isPaused || isCalibrating) return@postAtTime
            runCatching {
                val path = Path().apply { moveTo(cx, cy) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGesture(gesture, null, null)
            }
        }, tapToken, SystemClock.uptimeMillis() + delay)
    }

    private fun updateStartWpLabel() {
        val total = draftWaypoints.size
        if (!wpStartManual || total == 0) {
            wpStartInfoTv?.text = "Início: Automático (mais próximo)"
            return
        }
        val idx = wpStartIndex.coerceIn(0, total - 1)
        val obj = draftWaypoints[idx]
        val coordTxt = if (obj.optBoolean("isGlobalCoord", false)) {
            " (${obj.optInt("wx")},${obj.optInt("wy")})"
        } else ""
        val dirTxt = if (wpStartDir >= 0) "▶ Normal" else "◀ Inverso"
        wpStartInfoTv?.text = "Início: WP #${idx + 1}/$total$coordTxt $dirTxt"
    }

    private fun stepManualStartWp(delta: Int) {
        val total = draftWaypoints.size
        if (total == 0) {
            setStatusText("Selecione uma Hunt primeiro!")
            return
        }
        wpStartManual = true
        wpStartIndex = ((wpStartIndex + delta) % total + total) % total
        updateStartWpLabel()
        if (engine.isWaypointsEnabled) {
            engine.setStartWaypoint(wpStartIndex, wpStartDir)
        }
    }

    private fun setManualStartFirst() {
        val total = draftWaypoints.size
        if (total == 0) return
        wpStartManual = true
        wpStartIndex = 0
        wpStartDir = 1
        updateStartWpLabel()
        if (engine.isWaypointsEnabled) engine.setStartWaypoint(0, 1)
        setStatusText("Início definido: WP #1/$total (▶ Normal)")
    }

    private fun setManualStartLast() {
        val total = draftWaypoints.size
        if (total == 0) return
        wpStartManual = true
        wpStartIndex = total - 1
        wpStartDir = -1
        updateStartWpLabel()
        if (engine.isWaypointsEnabled) engine.setStartWaypoint(total - 1, -1)
        setStatusText("Início definido: WP #$total/$total (◀ Inverso)")
    }

    private fun toggleFishingAction() {
        val next = !engine.isFishingEnabled
        engine.isFishingEnabled = next
        if (next) {
            autoUnpauseIfNeeded()
            fishingToggleBtn?.text = "🎣 Pesca: ON"
            fishingToggleBtn?.background = makeBg(Color.parseColor("#16A34A"), 6, Color.parseColor("#4ADE80"), 1)
            setStatusText("Pesca ativada! Minimizando HUD...")
            setMinimizedState(true)
            ensureLoopRunning(forceRestart = true)
        } else {
            fishingToggleBtn?.text = "🎣 Pesca: OFF"
            fishingToggleBtn?.background = makeBg(Color.parseColor("#1E293B"), 6, Color.argb(80, 148, 163, 184), 1)
            setStatusText("Pesca desativada.")
            stopLoopIfIdle()
        }
    }

    private fun performDrag(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 175L) {
        if (engine.isPaused || isCalibrating) return
        if (!x1.isFinite() || !y1.isFinite() || !x2.isFinite() || !y2.isFinite()) return
        val dm = resources.displayMetrics
        val maxX = (dm.widthPixels - 2).coerceAtLeast(2).toFloat()
        val maxY = (dm.heightPixels - 2).coerceAtLeast(2).toFloat()
        val sx = x1.coerceIn(1f, maxX)
        val sy = y1.coerceIn(1f, maxY)
        val ex = x2.coerceIn(1f, maxX)
        val ey = y2.coerceIn(1f, maxY)
        val dur = durationMs.coerceIn(25L, 2500L)
        val now = System.currentTimeMillis()
        if (nextAvailableTapTime - now > 2500L) {
            nextAvailableTapTime = now
        }
        val delay = (nextAvailableTapTime - now).coerceIn(0L, 1200L)
        nextAvailableTapTime = maxOf(now, nextAvailableTapTime) + dur + 25L

        mainHandler.postAtTime({
            if (engine.isPaused || isCalibrating) return@postAtTime
            runCatching {
                val path = Path().apply {
                    moveTo(sx, sy)
                    lineTo(ex, ey)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, dur)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                dispatchGesture(gesture, null, null)
            }
        }, tapToken, SystemClock.uptimeMillis() + delay)
    }

    private fun playAlertBeep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_ALARM, 90)
            tg.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 600)
            mainHandler.postDelayed({ runCatching { tg.release() } }, 750L)
        } catch (_: Throwable) {}
    }
}
