package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class BestiaryEngine(
    private val onTap: (x: Float, y: Float, durationMs: Long) -> Unit,
    private val onKillCountUpdated: (current: Int, goal: Int) -> Unit,
    private val onGoalReached: () -> Unit,
    private val onStatusChanged: (status: String) -> Unit,
    private val onHurStatusChanged: (status: String) -> Unit = {},
    private val onAtkSStatusChanged: (status: String) -> Unit = {},
    private val onTaskKill: (taskKey: String) -> Unit = {},
    private val onVitalsUpdated: (hpPct: Int, mpPct: Int) -> Unit = { _, _ -> },
    private val onLowHpAlert: () -> Unit = {},
    private val onButtonRelocated: (key: String, x: Float, y: Float) -> Unit = { _, _, _ -> }
) {

    enum class State { IDLE, HUNTING, PATROL }

    private data class PigTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean,
        val behindFence: Boolean
    )

    private data class AnyTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean
    )

    private data class IgnoredSpot(
        val x: Float,
        val y: Float,
        val untilMs: Long
    )

    data class MinimapWaypoint(
        val label: String,
        val tpl: IntArray,      // 10x10 = 100 pixels do recorte do minimapa
        val dxPrev: Float = 0f, // vetor no minimapa deste WP até o WP anterior (normalizado por searchHalf)
        val dyPrev: Float = 0f,
        val hasPrevVec: Boolean = false
    )

    private data class MinimapMatch(
        val point: PointF,
        val mad: Float,
        val ncc: Float = 1f
    )

    var isRunning = false
    @Volatile
    private var pausedFlag = false
    val isPaused: Boolean
        get() = pausedFlag
    var isAutoHurEnabled = false
    var isAutoAtkSEnabled = false
    var isAutoAtkEnabled = false
    private var waypointsEnabledFlag = false
    val isWaypointsEnabled: Boolean
        get() = waypointsEnabledFlag

    // Módulo Healing (HP + Mana — sem Food)
    var isHealSpellEnabled = false
    var healSpellThreshold = 75
    var isHpPotEnabled = false
    var hpPotThreshold = 50
    var isMpPotEnabled = false
    var mpPotThreshold = 45
    var isLowHpAlertEnabled = true
    var lowHpAlertThreshold = 30

    var currentState = State.IDLE
    var killGoal = 10
    var currentKills = 0

    // Pontos calibrados (salvos permanentemente no BotService via SharedPreferences)
    var attackButton = PointF(0f, 0f)
    var chaseButton = PointF(0f, 0f)
    var hurButton = PointF(0f, 0f)
    var atkSButton = PointF(0f, 0f)
    var healSpellButton = PointF(0f, 0f)
    var hpPotButton = PointF(0f, 0f)
    var mpPotButton = PointF(0f, 0f)
    var touchpadCenter = PointF(0f, 0f)
    var minimapCenter = PointF(0f, 0f)

    // Área atual do HUD flutuante na tela (evita cliques do bot em cima do próprio painel)
    @Volatile private var hudLeft = 0f
    @Volatile private var hudTop = 0f
    @Volatile private var hudRight = 0f
    @Volatile private var hudBottom = 0f

    fun setHudRect(left: Float, top: Float, right: Float, bottom: Float) {
        hudLeft = left
        hudTop = top
        hudRight = right
        hudBottom = bottom
    }

    // Reconhecimento por imagem (12x12 pixels do miolo do ícone)
    private val iconTemplates = mutableMapOf<String, IntArray>()
    private val lastTemplateScanTime = mutableMapOf<String, Long>()
    private val templateGrid = 12
    private val templateScanCooldownMs = 2200L

    private var lastTapTime = 0L
    private var lastLockTapTime = 0L
    private var lastChaseTapTime = 0L
    private var lastPatrolTapTime = 0L
    private var lastActionTime = 0L
    private var lastCaptchaTapTime = 0L

    // Cooldowns de Healing & Poções
    private var lastHealSpellTime = 0L
    private var lastHpPotTime = 0L
    private var lastMpPotTime = 0L
    private var lastLowHpAlertTime = 0L
    private var lastReportedHp = -1
    private var lastReportedMp = -1
    private val healSpellCooldownMs = 1900L
    private val potionCooldownMs = 1300L
    private val lowHpAlertCooldownMs = 4000L

    // Controle do Auto-Hur (espera até faltar ~1s para renovar, nunca spamma)
    private var lastHurCastTime = 0L
    private var lastHurUiText = ""
    private val hurDurationMs = 24000L

    // Controle do Auto-AtkS (mesma lógica segura sem spam)
    private var lastAtkSCastTime = 0L
    private var lastAtkSUiText = ""
    private val atkSDurationMs = 24000L

    // Cooldown global entre magias (evita "Você está exausto.")
    private var lastAnySpellCastTime = 0L
    private val spellGlobalCooldownMs = 2300L

    // Retorno automático ao chiqueirinho pelo minimapa após 30s sem atacar porco
    private var lastPigAttackTime = 0L
    private val noPigReturnTimeoutMs = 30000L
    private var returnViaMapStep = 0
    private var returnViaMapTime = 0L

    // Controle de alvo do Bestiário: Porco
    private var hadLockedTarget = false
    private var confirmedRedBox = false
    private var lastLockedDist = Float.MAX_VALUE
    private var bestApproachDist = Float.MAX_VALUE
    private var lastProgressTime = 0L
    private var meleeSince = 0L
    private var noPigSince = 0L

    // Controle de alvo do Auto Atk (ataca todos os targets próximos)
    private var hadAnyLockedTarget = false
    private var lastAnyLockedDist = Float.MAX_VALUE
    private var bestAnyDist = Float.MAX_VALUE
    private var lastAnyProgressTime = 0L
    private var lastAutoAtkTapTime = 0L
    private var lastApproachWalkTime = 0L
    private var noAnyTargetSince = 0L

    // Waypoints por posição exata no Minimapa (estilo "Stand" do ElfBot NG)
    private val activeWaypoints = mutableListOf<MinimapWaypoint>()
    private var currentWpIndex = 0
    private var prevWpIndex = -1
    private var nextWpReadyTime = 0L
    private var wpStartedAt = 0L
    private var wpNotFoundCount = 0
    private var wpStuckFrames = 0
    private var wpInitialized = false
    private var lastWpDirX = 0f
    private var lastWpDirY = 0f
    private val mmGrid = 10

    // Rota estilo bot de Tibia: vai-e-volta opcional, timeout por falta de progresso e recuperação de rota
    var waypointPingPong = true           // true = vai-e-volta (1→19→18→1), false = loop (1→19→1)
    private var wpDirection = 1
    private var wpBestDistMm = Float.MAX_VALUE
    private var wpTotalStartedAt = 0L
    private var wpGuidedSteps = 0
    private var lastWpFullScanTime = 0L
    private val wpNoProgressTimeoutMs = 7500L
    private val wpHardTimeoutMs = 13000L

    // Auto Atk estilo bot de Tibia
    private var lockLostSince = 0L
    private var lastKillTime = 0L
    private var lastCombatTime = 0L
    private val killConfirmMs = 700L          // alvo precisa sumir por este tempo para contar como abatido
    private val postKillGraceMs = 600L        // espera pelo próximo bicho antes de voltar a andar na rota
    private val idleSwordIntervalMs = 900L    // sem rota: espada a cada 0,9s
    private val idleSwordIntervalWpMs = 4000L // com rota: espada só de vez em quando

    private val ignoredSpots = mutableListOf<IgnoredSpot>()

    // Coleira para manter a patrulha perto do spot
    private var offsetX = 0f
    private var offsetY = 0f
    private var chaseVecX = 0f
    private var chaseVecY = 0f
    private var lastPatrolVecX = 0f
    private var lastPatrolVecY = 0f
    var leashTiles = 5.5f

    private val patrolDirs = arrayOf(
        Pair(0f, -2.4f),   // 0: Cima
        Pair(-2.4f, 0f),   // 1: Esquerda
        Pair(0f, 2.4f),    // 2: Baixo
        Pair(2.4f, 0f),    // 3: Direita
        Pair(-2.0f, -2.0f),// 4: Cima-Esquerda
        Pair(2.0f, -2.0f), // 5: Cima-Direita
        Pair(-2.0f, 2.0f), // 6: Baixo-Esquerda
        Pair(2.0f, 2.0f)   // 7: Baixo-Direita
    )
    private var patrolDirIdx = 0
    private var lastMovedDirIdx = -1
    private var sameDirSteps = 0
    private var prevFrameSig: IntArray? = null

    private val tapGapMs = 220L
    private val uiButtonTapDurationMs = 95L
    private val mapTapDurationMs = 60L
    private val noPigPatrolDelayMs = 2800L

    fun setButtonTemplate(key: String, template: IntArray) {
        if (template.size == templateGrid * templateGrid) {
            iconTemplates[key] = template
        }
    }

    fun hasButtonTemplate(key: String): Boolean = iconTemplates.containsKey(key)

    private fun getButtonPoint(key: String): PointF = when (key) {
        "hurBtn" -> hurButton
        "atkSBtn" -> atkSButton
        "healSpellBtn" -> healSpellButton
        "hpPotBtn" -> hpPotButton
        "mpPotBtn" -> mpPotButton
        "chaseBtn" -> chaseButton
        "attackBtn" -> attackButton
        else -> PointF(0f, 0f)
    }

    private fun setButtonPoint(key: String, pt: PointF) {
        when (key) {
            "hurBtn" -> hurButton = pt
            "atkSBtn" -> atkSButton = pt
            "healSpellBtn" -> healSpellButton = pt
            "hpPotBtn" -> hpPotButton = pt
            "mpPotBtn" -> mpPotButton = pt
            "chaseBtn" -> chaseButton = pt
            "attackBtn" -> attackButton = pt
        }
    }

    /**
     * Localiza o botão pelo desenho salvo:
     * 1) Checa rápido (<1ms) se o ícone ainda está na posição salva.
     * 2) Se você arrastou para outro canto, varre a tela, acha o desenho e atualiza a posição sozinho.
     */
    private fun resolveButtonPosition(
        frame: Bitmap,
        key: String,
        now: Long,
        defaultXRatio: Float = 0f,
        defaultYRatio: Float = 0f
    ): PointF {
        val current = getButtonPoint(key)
        val template = iconTemplates[key]
        val patchSize = (frame.height * 0.040f).toInt().coerceIn(32, 64)

        if (template != null) {
            // 1) Checagem instantânea na última posição conhecida
            if (current.x > 0f && current.y > 0f) {
                val mad = computeTemplateMad(frame, current.x.toInt(), current.y.toInt(), patchSize, template)
                if (mad < 34f) {
                    return current
                }
            }

            // 2) Não está mais lá: varre a tela (respeitando intervalo anti-lag caso o ícone esteja em cooldown)
            val lastScan = lastTemplateScanTime[key] ?: 0L
            if (now - lastScan >= templateScanCooldownMs) {
                lastTemplateScanTime[key] = now
                val found = findTemplateOnScreen(frame, patchSize, template)
                if (found != null) {
                    setButtonPoint(key, found)
                    onButtonRelocated(key, found.x, found.y)
                    return found
                }
            }
        }

        if (current.x > 0f && current.y > 0f) return current
        if (defaultXRatio > 0f && defaultYRatio > 0f) {
            return PointF(frame.width * defaultXRatio, frame.height * defaultYRatio)
        }
        return PointF(0f, 0f)
    }

    private fun computeTemplateMad(
        frame: Bitmap,
        cx: Int,
        cy: Int,
        patchSize: Int,
        template: IntArray
    ): Float {
        val w = frame.width
        val h = frame.height
        val half = patchSize / 2
        val x0 = cx - half
        val y0 = cy - half
        if (x0 < 0 || y0 < 0 || x0 + patchSize >= w || y0 + patchSize >= h) return 999f

        var totalDiff = 0L
        val step = patchSize.toFloat() / templateGrid.toFloat()
        var idx = 0
        for (gy in 0 until templateGrid) {
            val py = (y0 + (gy + 0.5f) * step).toInt().coerceIn(0, h - 1)
            for (gx in 0 until templateGrid) {
                val px = (x0 + (gx + 0.5f) * step).toInt().coerceIn(0, w - 1)
                val p = frame.getPixel(px, py)
                val t = template[idx++]
                totalDiff += abs(Color.red(p) - Color.red(t)) +
                    abs(Color.green(p) - Color.green(t)) +
                    abs(Color.blue(p) - Color.blue(t))
            }
        }
        return totalDiff.toFloat() / (templateGrid * templateGrid * 3f)
    }

    private fun computeCoarseMad(
        frame: Bitmap,
        cx: Int,
        cy: Int,
        patchSize: Int,
        template: IntArray
    ): Float {
        val w = frame.width
        val h = frame.height
        val half = patchSize / 2
        val x0 = cx - half
        val y0 = cy - half
        if (x0 < 0 || y0 < 0 || x0 + patchSize >= w || y0 + patchSize >= h) return 999f

        val step = patchSize.toFloat() / templateGrid.toFloat()
        var totalDiff = 0L
        var count = 0
        // Amostra 9 pontos-chave (3x3) para descartar rápido o que não combina
        for (gy in intArrayOf(2, 6, 9)) {
            val py = (y0 + (gy + 0.5f) * step).toInt().coerceIn(0, h - 1)
            for (gx in intArrayOf(2, 6, 9)) {
                val px = (x0 + (gx + 0.5f) * step).toInt().coerceIn(0, w - 1)
                val p = frame.getPixel(px, py)
                val t = template[gy * templateGrid + gx]
                totalDiff += abs(Color.red(p) - Color.red(t)) +
                    abs(Color.green(p) - Color.green(t)) +
                    abs(Color.blue(p) - Color.blue(t))
                count++
            }
        }
        return totalDiff.toFloat() / (count * 3f)
    }

    private fun findTemplateOnScreen(
        frame: Bitmap,
        patchSize: Int,
        template: IntArray
    ): PointF? {
        val w = frame.width
        val h = frame.height
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, 0, 0, w, h)

        val margin = patchSize / 2 + 4
        val half = patchSize / 2
        val stepF = patchSize.toFloat() / templateGrid.toFloat()
        val step = 12

        fun coarseFromBuf(cx: Int, cy: Int): Float {
            val x0 = cx - half
            val y0 = cy - half
            var diff = 0L
            for (gy in intArrayOf(2, 6, 9)) {
                val py = (y0 + (gy + 0.5f) * stepF).toInt().coerceIn(0, h - 1)
                val rowOff = py * w
                for (gx in intArrayOf(2, 6, 9)) {
                    val px = (x0 + (gx + 0.5f) * stepF).toInt().coerceIn(0, w - 1)
                    val p = pixels[rowOff + px]
                    val t = template[gy * templateGrid + gx]
                    diff += abs(((p shr 16) and 0xFF) - ((t shr 16) and 0xFF)) +
                        abs(((p shr 8) and 0xFF) - ((t shr 8) and 0xFF)) +
                        abs((p and 0xFF) - (t and 0xFF))
                }
            }
            return diff.toFloat() / 27f
        }

        fun fullFromBuf(cx: Int, cy: Int): Float {
            val x0 = cx - half
            val y0 = cy - half
            var diff = 0L
            var idx = 0
            for (gy in 0 until templateGrid) {
                val py = (y0 + (gy + 0.5f) * stepF).toInt().coerceIn(0, h - 1)
                val rowOff = py * w
                for (gx in 0 until templateGrid) {
                    val px = (x0 + (gx + 0.5f) * stepF).toInt().coerceIn(0, w - 1)
                    val p = pixels[rowOff + px]
                    val t = template[idx++]
                    diff += abs(((p shr 16) and 0xFF) - ((t shr 16) and 0xFF)) +
                        abs(((p shr 8) and 0xFF) - ((t shr 8) and 0xFF)) +
                        abs((p and 0xFF) - (t and 0xFF))
                }
            }
            return diff.toFloat() / (templateGrid * templateGrid * 3f)
        }

        var bestMad = 34f
        var bestX = -1
        var bestY = -1

        var y = margin
        while (y < h - margin) {
            var x = margin
            while (x < w - margin) {
                if (coarseFromBuf(x, y) < 44f) {
                    val full = fullFromBuf(x, y)
                    if (full < bestMad) {
                        bestMad = full
                        bestX = x
                        bestY = y
                    }
                }
                x += step
            }
            y += step
        }

        if (bestX < 0) return null

        var refinedX = bestX
        var refinedY = bestY
        for (dy in -8..8 step 4) {
            for (dx in -8..8 step 4) {
                val nx = (bestX + dx).coerceIn(margin, w - margin - 1)
                val ny = (bestY + dy).coerceIn(margin, h - margin - 1)
                val mad = fullFromBuf(nx, ny)
                if (mad < bestMad) {
                    bestMad = mad
                    refinedX = nx
                    refinedY = ny
                }
            }
        }
        return PointF(refinedX.toFloat(), refinedY.toFloat())
    }

    fun isHealingActive(): Boolean {
        return isHealSpellEnabled || isHpPotEnabled || isMpPotEnabled || isLowHpAlertEnabled
    }

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.HUNTING
        val now = System.currentTimeMillis()
        lastActionTime = now
        lastTapTime = 0L
        lastLockTapTime = 0L
        lastChaseTapTime = 0L
        lastPatrolTapTime = 0L
        hadLockedTarget = false
        confirmedRedBox = false
        lastLockedDist = Float.MAX_VALUE
        bestApproachDist = Float.MAX_VALUE
        lastProgressTime = now
        lastPigAttackTime = now
        returnViaMapStep = 0
        returnViaMapTime = 0L
        meleeSince = 0L
        noPigSince = 0L
        ignoredSpots.clear()
        patrolDirIdx = 0
        lastMovedDirIdx = -1
        sameDirSteps = 0
        prevFrameSig = null
        offsetX = 0f; offsetY = 0f
        chaseVecX = 0f; chaseVecY = 0f
        lastPatrolVecX = 0f; lastPatrolVecY = 0f
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        pausedFlag = false
        currentState = State.IDLE
        hadLockedTarget = false
        confirmedRedBox = false
        returnViaMapStep = 0
        prevFrameSig = null
        ignoredSpots.clear()
        onStatusChanged("Parado")
    }

    fun setPaused(paused: Boolean) {
        pausedFlag = paused
        if (paused) {
            onStatusChanged("Pausado")
        } else if (isRunning || isAutoAtkEnabled || isWaypointsEnabled) {
            val now = System.currentTimeMillis()
            lastProgressTime = now
            lastPigAttackTime = now
            lastAnyProgressTime = now
            returnViaMapStep = 0
            nextWpReadyTime = 0L
            wpStartedAt = now
            wpTotalStartedAt = now
            wpGuidedSteps = 0
            wpBestDistMm = Float.MAX_VALUE
            lockLostSince = 0L
            onStatusChanged("Retomando...")
        }
    }

    fun setAutoHur(enabled: Boolean) {
        isAutoHurEnabled = enabled
        if (enabled) {
            lastHurCastTime = 0L
            emitHurStatus("Ativando...")
        } else {
            emitHurStatus("OFF")
        }
    }

    fun setAutoAtkS(enabled: Boolean) {
        isAutoAtkSEnabled = enabled
        if (enabled) {
            lastAtkSCastTime = 0L
            emitAtkSStatus("Ativando...")
        } else {
            emitAtkSStatus("OFF")
        }
    }

    fun setAutoAtk(enabled: Boolean) {
        isAutoAtkEnabled = enabled
        val now = System.currentTimeMillis()
        hadAnyLockedTarget = false
        lastAnyLockedDist = Float.MAX_VALUE
        bestAnyDist = Float.MAX_VALUE
        lastAnyProgressTime = now
        lastAutoAtkTapTime = 0L
        lastApproachWalkTime = 0L
        noAnyTargetSince = 0L
        lockLostSince = 0L
        lastKillTime = 0L
        lastCombatTime = 0L
        if (enabled) {
            onStatusChanged("Auto Atk ON: buscando alvos...")
        } else if (!isRunning && !isWaypointsEnabled) {
            onStatusChanged("Parado")
        }
    }

    fun loadMinimapWaypoints(wps: List<MinimapWaypoint>) {
        activeWaypoints.clear()
        activeWaypoints.addAll(wps)
        currentWpIndex = 0
        prevWpIndex = -1
        nextWpReadyTime = 0L
        wpStartedAt = 0L
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpInitialized = false
        lastWpDirX = 0f
        lastWpDirY = 0f
        wpDirection = 1
        wpBestDistMm = Float.MAX_VALUE
        wpTotalStartedAt = 0L
        wpGuidedSteps = 0
        lastWpFullScanTime = 0L
    }

    fun setWaypointsEnabled(enabled: Boolean) {
        waypointsEnabledFlag = enabled
        nextWpReadyTime = 0L
        wpStartedAt = System.currentTimeMillis()
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpInitialized = false
        prevWpIndex = -1
        wpDirection = 1
        wpBestDistMm = Float.MAX_VALUE
        wpTotalStartedAt = wpStartedAt
        wpGuidedSteps = 0
        if (enabled) {
            if (activeWaypoints.isEmpty()) {
                waypointsEnabledFlag = false
                onStatusChanged("Nenhuma posição na Hunt!")
            } else {
                onStatusChanged("Waypoints ON (${activeWaypoints.size} pontos)")
            }
        } else if (!isRunning && !isAutoAtkEnabled) {
            onStatusChanged("Parado")
        }
    }

    fun getMinimapCenter(screenW: Int, screenH: Int): PointF {
        val cx = if (minimapCenter.x > 0f) minimapCenter.x else screenW * 0.9595f
        val cy = if (minimapCenter.y > 0f) minimapCenter.y else screenH * 0.1035f
        return PointF(cx, cy)
    }

    /**
     * Captura a "digital visual" (10x10 pixels com média de bloco) do terreno ao redor do personagem no minimapa.
     * Patch compacto (0.022w x 0.046h) dobra o alcance de busca dentro do quadrado do minimapa.
     */
    fun extractMinimapTemplate(frame: Bitmap): IntArray? {
        val w = frame.width
        val h = frame.height
        val center = getMinimapCenter(w, h)
        val patchW = (w * 0.030f).toInt().coerceIn(22, 88)
        val patchH = (h * 0.062f).toInt().coerceIn(22, 88)
        val x0 = center.x.toInt() - patchW / 2
        val y0 = center.y.toInt() - patchH / 2
        if (x0 < 0 || y0 < 0 || x0 + patchW >= w || y0 + patchH >= h) return null

        val out = IntArray(mmGrid * mmGrid)
        val stepX = patchW.toFloat() / mmGrid.toFloat()
        val stepY = patchH.toFloat() / mmGrid.toFloat()
        var idx = 0
        for (gy in 0 until mmGrid) {
            val pyc = (y0 + (gy + 0.5f) * stepY).toInt().coerceIn(1, h - 2)
            val py0 = (pyc - 1).coerceAtLeast(0)
            val py1 = (pyc + 1).coerceAtMost(h - 1)
            for (gx in 0 until mmGrid) {
                val pxc = (x0 + (gx + 0.5f) * stepX).toInt().coerceIn(1, w - 2)
                val px0 = (pxc - 1).coerceAtLeast(0)
                val px1 = (pxc + 1).coerceAtMost(w - 1)
                val p1 = frame.getPixel(px0, py0)
                val p2 = frame.getPixel(px1, py0)
                val p3 = frame.getPixel(pxc, pyc)
                val p4 = frame.getPixel(px0, py1)
                val p5 = frame.getPixel(px1, py1)
                val r = (Color.red(p1) + Color.red(p2) + Color.red(p3) + Color.red(p4) + Color.red(p5)) / 5
                val g = (Color.green(p1) + Color.green(p2) + Color.green(p3) + Color.green(p4) + Color.green(p5)) / 5
                val b = (Color.blue(p1) + Color.blue(p2) + Color.blue(p3) + Color.blue(p4) + Color.blue(p5)) / 5
                out[idx++] = Color.rgb(r, g, b)
            }
        }
        return out
    }

    /**
     * Ao gravar um novo waypoint WP(k), localiza o WP(k-1) no minimapa atual
     * para salvar a direção exata entre os dois pontos (mesmo em corredores retos).
     */
    fun measureOffsetToTemplate(frame: Bitmap, prevTpl: IntArray): PointF? {
        val w = frame.width
        val h = frame.height
        val mmCenter = getMinimapCenter(w, h)
        val patchW = (w * 0.030f).toInt().coerceIn(22, 88)
        val patchH = (h * 0.062f).toInt().coerceIn(22, 88)
        val searchHalfW = (w * 0.038f).toInt().coerceIn(28, 112)
        val searchHalfH = (h * 0.080f).toInt().coerceIn(28, 118)
        val match = findMinimapWaypoint(
            frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH, prevTpl,
            expectedDir = null, minNcc = 0.42f, maxMad = 20f
        ) ?: return null
        val dxNorm = (match.point.x - mmCenter.x) / searchHalfW.toFloat().coerceAtLeast(1f)
        val dyNorm = (match.point.y - mmCenter.y) / searchHalfH.toFloat().coerceAtLeast(1f)
        return PointF(dxNorm, dyNorm)
    }

    fun isValidMinimapTemplate(tpl: IntArray): Boolean {
        if (tpl.size != mmGrid * mmGrid) return false
        var sumLum = 0L
        for (p in tpl) {
            sumLum += (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
        }
        // Só rejeita tela 100% preta de transição/loading (permite cavernas muito escuras)
        return (sumLum / tpl.size) >= 8L
    }

    /**
     * Compara diretamente dois recortes 10x10 do minimapa (ignorando apenas os 4 pixels centrais do jogador).
     * Funciona em qualquer bioma, inclusive neve/gelo (branco) e cavernas escuras.
     */
    fun compareMinimapTemplates(t1: IntArray, t2: IntArray): Float {
        if (t1.size != mmGrid * mmGrid || t2.size != mmGrid * mmGrid) return 999f
        var diff = 0L
        var count = 0
        for (gy in 0 until mmGrid) {
            for (gx in 0 until mmGrid) {
                if (gx in 4..5 && gy in 4..5) continue
                val p1 = t1[gy * mmGrid + gx]
                val p2 = t2[gy * mmGrid + gx]
                val r1 = (p1 shr 16) and 0xFF; val g1 = (p1 shr 8) and 0xFF; val b1 = p1 and 0xFF
                val r2 = (p2 shr 16) and 0xFF; val g2 = (p2 shr 8) and 0xFF; val b2 = p2 and 0xFF
                diff += abs(r1 - r2) + abs(g1 - g2) + abs(b1 - b2)
                count++
            }
        }
        if (count < 40) return 999f
        return diff.toFloat() / (count * 3f)
    }

    fun getTouchpadTarget(dir: String, screenW: Int, screenH: Int): PointF {
        val cx = if (touchpadCenter.x > 0f) touchpadCenter.x else screenW * 0.125f
        val cy = if (touchpadCenter.y > 0f) touchpadCenter.y else screenH * 0.770f
        val offY = screenH * 0.100f
        val offX = (screenW * 0.050f).coerceAtLeast(screenH * 0.095f)
        return when (dir) {
            "U" -> PointF(cx, (cy - offY).coerceAtLeast(10f))
            "D" -> PointF(cx, (cy + offY).coerceAtMost(screenH - 10f))
            "L" -> PointF((cx - offX).coerceAtLeast(10f), cy)
            "R" -> PointF((cx + offX).coerceAtMost(screenW - 10f), cy)
            else -> PointF(cx, cy)
        }
    }

    private fun emitHurStatus(text: String) {
        if (text != lastHurUiText) {
            lastHurUiText = text
            onHurStatusChanged(text)
        }
    }

    private fun emitAtkSStatus(text: String) {
        if (text != lastAtkSUiText) {
            lastAtkSUiText = text
            onAtkSStatusChanged(text)
        }
    }

    private fun canTap(now: Long): Boolean = (now - lastTapTime) >= tapGapMs

    private fun tapMap(now: Long, x: Float, y: Float, jitter: Float = 3f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy, mapTapDurationMs)
        lastTapTime = now
    }

    private fun tapUiButton(now: Long, x: Float, y: Float) {
        val jx = x + Random.nextFloat() * 4f - 2f
        val jy = y + Random.nextFloat() * 4f - 2f
        onTap(jx, jy, uiButtonTapDurationMs)
        lastTapTime = now
    }

    fun processFrame(frame: Bitmap) {
        if (isPaused) return
        if (!isRunning && !isAutoHurEnabled && !isAutoAtkSEnabled && !isAutoAtkEnabled && !isWaypointsEnabled && !isHealingActive()) return
        val now = System.currentTimeMillis()

        // -1) Prioridade máxima: detectar e clicar no Captcha ("Não Estou Trapaceando")
        if (checkAndDismissCaptcha(frame, now)) return

        // 0) Módulo Healing (leitura real de HP% e Mana%, Poção HP, Magia de Cura, Poção MP e Alarme)
        if (isHealingActive()) {
            if (processHealing(frame, now)) return
        }

        // 0.2) Buffs automáticos (Hur e AtkS) com trava de tempo real para nunca spammar
        if (isAutoHurEnabled) {
            if (checkAndRenewHur(frame, now)) return
        }
        if (isAutoAtkSEnabled) {
            if (checkAndRenewAtkS(frame, now)) return
        }

        val tileSize = frame.height * 0.0914f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        val currSig = captureFrameSignature(frame)
        val cameraMoved = prevFrameSig?.let { hasCameraMoved(it, currSig) } ?: true
        prevFrameSig = currSig

        // Modo Auto Atk (ataca todos os targets próximos) quando o Bestiário: Porco não está ativo
        if (isAutoAtkEnabled && !isRunning) {
            processAutoAtkFrame(frame, now, charX, charY, tileSize, cameraMoved)
            return
        }

        // Se Waypoints está ligado sozinho (sem Bestiário e sem Auto Atk), executa o percurso contínuo
        if (!isRunning) {
            if (isWaypointsEnabled && activeWaypoints.isNotEmpty()) {
                handleWaypointStep(frame, now, cameraMoved)
            }
            return
        }

        // 0.5) Se passou de 30s sem atacar nenhum porco (e Waypoints não está ativo), volta ao chiqueirinho pelo minimapa
        if (!isWaypointsEnabled && handleReturnToPenViaMinimap(frame, now)) return

        ignoredSpots.removeAll { it.untilMs <= now }

        if (lastPatrolTapTime > 0L && now - lastPatrolTapTime in 700L..2200L && !cameraMoved) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
            lastPatrolTapTime = 0L
            offsetX -= lastPatrolVecX; offsetY -= lastPatrolVecY
            lastPatrolVecX = 0f; lastPatrolVecY = 0f
        }

        val chaseOn = if (chaseButton.x > 0f && chaseButton.y > 0f) isChaseModeActive(frame) else true
        val allPigs = findAllPigs(frame, charX, charY, tileSize)
        val lockedPig = allPigs.firstOrNull { it.isLocked }

        // 1) Garante Modo Perseguir ligado sem ficar travando o ataque
        if (!chaseOn && allPigs.isNotEmpty() && now - lastChaseTapTime >= 2200L && canTap(now)) {
            tapChaseButton(frame, now)
            onStatusChanged("Ligando Perseguir...")
            return
        }

        // 2) Se JÁ existe um Porco travado com mira vermelha:
        if (lockedPig != null) {
            noPigSince = 0L
            lastPigAttackTime = now
            hadLockedTarget = true
            confirmedRedBox = true
            lastLockedDist = lockedPig.dist
            currentState = State.HUNTING

            if (lockedPig.dist <= tileSize * 1.55f) {
                if (meleeSince == 0L) meleeSince = now
                lastProgressTime = now
                bestApproachDist = lockedPig.dist

                if (attackButton.x > 0f && attackButton.y > 0f && now - lastTapTime > 1200L) {
                    tapUiButton(now, attackButton.x, attackButton.y)
                }

                if (now - meleeSince > 4000L) {
                    blacklistSpot(lockedPig.x, lockedPig.y, now + 3000L)
                    meleeSince = 0L
                    hadLockedTarget = false
                    confirmedRedBox = false
                    pickAndLockNextPig(frame, allPigs, now, charX, charY, tileSize, exclude = lockedPig)
                } else {
                    onStatusChanged("Atacando Porco...")
                }
                return
            }

            meleeSince = 0L
            if (cameraMoved || lockedPig.dist < bestApproachDist - tileSize * 0.22f) {
                lastProgressTime = now
            }
            if (lockedPig.dist < bestApproachDist) {
                bestApproachDist = lockedPig.dist
            }

            if (now - lastProgressTime > 2400L) {
                blacklistSpot(lockedPig.x, lockedPig.y, now + 4000L)
                hadLockedTarget = false
                confirmedRedBox = false
                lastProgressTime = now
                bestApproachDist = Float.MAX_VALUE
                onStatusChanged("Alvo inacessível, trocando...")
                if (!pickAndLockNextPig(frame, allPigs, now, charX, charY, tileSize, exclude = lockedPig)) {
                    doPatrolStep(frame, now, charX, charY, tileSize)
                }
                return
            }

            onStatusChanged("Perseguindo Porco...")
            return
        }

        // 3) Nenhum Porco travado no frame atual:
        if (now - lastLockTapTime < 300L) {
            return
        }

        var justKilled = false
        if (hadLockedTarget && confirmedRedBox && lastLockedDist <= tileSize * 3.0f) {
            hadLockedTarget = false
            confirmedRedBox = false
            lastLockedDist = Float.MAX_VALUE
            meleeSince = 0L
            registerKill()
            currentKills++
            onKillCountUpdated(currentKills, killGoal)
            onTaskKill("porco")
            justKilled = true

            if (currentKills >= killGoal) {
                stop()
                onGoalReached()
                return
            }
        } else {
            hadLockedTarget = false
            confirmedRedBox = false
            meleeSince = 0L
        }

        // 4) Transição instantânea para o próximo Porco
        val lockedNext = pickAndLockNextPig(
            frame = frame,
            allPigs = allPigs,
            now = now,
            charX = charX,
            charY = charY,
            tileSize = tileSize,
            exclude = null,
            statusPrefix = if (justKilled) "Abate ($currentKills/$killGoal) → " else ""
        )

        if (lockedNext) {
            currentState = State.HUNTING
            return
        }

        // 5) Nenhum Porco disponível na tela: Auto Atk / Waypoints / patrulha
        if (isAutoAtkEnabled) {
            processAutoAtkFrame(frame, now, charX, charY, tileSize, cameraMoved)
            return
        }

        if (isWaypointsEnabled && activeWaypoints.isNotEmpty()) {
            handleWaypointStep(frame, now, cameraMoved)
            return
        }

        if (noPigSince == 0L) noPigSince = now
        if (now - noPigSince >= noPigPatrolDelayMs) {
            if (cameraMoved && now - lastPatrolTapTime < 1300L) return
            doPatrolStep(frame, now, charX, charY, tileSize)
        } else {
            onStatusChanged(
                if (justKilled) "Abate ($currentKills/$killGoal) - Procurando..." else "Procurando Porco..."
            )
        }
    }

    /**
     * Lê a porcentagem real das barras de Vida (vermelha) e Mana (azul) no canto superior esquerdo
     * e executa Poção de Vida, Magia de Cura, Poção de Mana e Alarme de HP Crítico.
     */
    private fun processHealing(frame: Bitmap, now: Long): Boolean {
        val hpPct = readBarPercent(frame, isHp = true)
        val mpPct = readBarPercent(frame, isHp = false)

        if (hpPct != lastReportedHp || mpPct != lastReportedMp) {
            lastReportedHp = hpPct
            lastReportedMp = mpPct
            onVitalsUpdated(hpPct, mpPct)
        }

        // Alarme sonoro se HP cair abaixo do limite crítico
        if (isLowHpAlertEnabled && hpPct in 1..lowHpAlertThreshold) {
            if (now - lastLowHpAlertTime >= lowHpAlertCooldownMs) {
                lastLowHpAlertTime = now
                onLowHpAlert()
            }
        }

        // 1) Prioridade de emergência: Poção de Vida (acha pela imagem mesmo se mover na tela)
        if (isHpPotEnabled && hpPct in 1..hpPotThreshold && (hpPotButton.x > 0f || hasButtonTemplate("hpPotBtn"))) {
            if (now - lastHpPotTime >= potionCooldownMs && canTap(now)) {
                val pt = resolveButtonPosition(frame, "hpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHpPotTime = now
                    onStatusChanged("Usando Poção HP ($hpPct%)!")
                    return true
                }
            }
        }

        // 2) Magia de Cura (acha pela imagem mesmo se mover na tela)
        if (isHealSpellEnabled && hpPct in 1..healSpellThreshold && (healSpellButton.x > 0f || hasButtonTemplate("healSpellBtn"))) {
            if (now - lastHealSpellTime >= healSpellCooldownMs && now - lastAnySpellCastTime >= 1600L && canTap(now)) {
                val pt = resolveButtonPosition(frame, "healSpellBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastHealSpellTime = now
                    lastAnySpellCastTime = now
                    onStatusChanged("Usando Magia Cura ($hpPct%)!")
                    return true
                }
            }
        }

        // 3) Poção de Mana (acha pela imagem mesmo se mover na tela)
        if (isMpPotEnabled && mpPct in 1..mpPotThreshold && (mpPotButton.x > 0f || hasButtonTemplate("mpPotBtn"))) {
            if (now - lastMpPotTime >= potionCooldownMs && canTap(now)) {
                val pt = resolveButtonPosition(frame, "mpPotBtn", now)
                if (pt.x > 0f && pt.y > 0f) {
                    tapUiButton(now, pt.x, pt.y)
                    lastMpPotTime = now
                    onStatusChanged("Usando Poção MP ($mpPct%)!")
                    return true
                }
            }
        }

        return false
    }

    /**
     * Mede a porcentagem preenchida da barra de HP (vermelha, topo) ou Mana (azul, logo abaixo)
     * no canto superior esquerdo do Kakele. Retorna -1 se a barra não estiver visível (ex.: tela de menu/mapa).
     */
    private fun readBarPercent(frame: Bitmap, isHp: Boolean): Int {
        val w = frame.width
        val h = frame.height

        // Faixa horizontal das barras de status no Kakele (canto superior esquerdo)
        val xStart = (w * 0.112f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.262f).toInt().coerceIn(xStart + 10, w - 1)

        // Faixa vertical real na tela do celular: HP em ~1.2%..5.5%, Mana em ~5.8%..10.5%
        val yStart = (h * if (isHp) 0.012f else 0.058f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * if (isHp) 0.055f else 0.105f).toInt().coerceIn(yStart + 2, h - 1)

        var bestRowY = -1
        var bestRowScore = 0

        for (y in yStart..yEnd step 2) {
            var filled = 0
            var emptyDark = 0
            for (x in xStart..xEnd step 4) {
                val p = frame.getPixel(x, y)
                if (isHp && isHpBarFilled(p)) filled++
                else if (!isHp && isMpBarBlue(p)) filled++
                else if (isBarEmptyDark(p)) emptyDark++
            }
            val score = filled * 2 + emptyDark
            if (filled >= 3 && score > bestRowScore) {
                bestRowScore = score
                bestRowY = y
            }
        }

        if (bestRowY == -1) return -1

        var barLeft = -1
        var barRight = -1
        var lastFilledX = -1

        for (x in xStart..xEnd step 2) {
            val p = frame.getPixel(x, bestRowY)
            val isFilled = if (isHp) isHpBarFilled(p) else isMpBarBlue(p)
            val isEmpty = isBarEmptyDark(p)
            if (isFilled || isEmpty) {
                if (barLeft == -1) barLeft = x
                barRight = x
                if (isFilled) lastFilledX = x
            }
        }

        val totalWidth = barRight - barLeft
        if (barLeft == -1 || totalWidth < (w * 0.05f).toInt()) return -1
        if (lastFilledX <= barLeft) return 1

        val pct = (((lastFilledX - barLeft).toFloat() / totalWidth.toFloat()) * 100f).toInt()
        return pct.coerceIn(1, 100)
    }

    private fun isHpBarFilled(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // No Kakele a barra de HP cheia é VERDE (fica amarela/vermelha ao baixar)
        val isGreen = g >= 85 && (g - r) >= 14 && (g - b) >= 8
        val isYellow = r >= 165 && g >= 140 && b <= 70
        val isRed = r >= 145 && g <= 75 && b <= 75 && (r - g) >= 75
        return isGreen || isYellow || isRed
    }

    private fun isMpBarBlue(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b >= 130 && r <= 95 && (b - r) >= 60
    }

    private fun isBarEmptyDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 10..65 && g in 10..65 && b in 10..70 && abs(r - g) < 20
    }

    /**
     * Auto Atk estilo bot de Tibia:
     * 1) Criatura na tela SEMPRE tem prioridade sobre andar: trava, persegue e luta até morrer.
     * 2) A morte só é confirmada se o alvo some por ~0,7s (ignora piscadas da detecção e não conta kill falso).
     * 3) Sem criatura na tela: segue a rota de Waypoints (se ligada) ou procura alvo com a espada.
     * 4) Depois da luta a rota é retomada no MESMO waypoint (a luta não conta no timeout do ponto).
     */
    private fun processAutoAtkFrame(
        frame: Bitmap,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float,
        cameraMoved: Boolean
    ) {
        ignoredSpots.removeAll { it.untilMs <= now }

        val hasChaseCalibrated = chaseButton.x > 0f && chaseButton.y > 0f
        val chaseOn = if (hasChaseCalibrated) isChaseModeActive(frame) else false
        val lockedTarget = findAnyLockedTarget(frame, charX, charY, tileSize)
        val routeOn = isWaypointsEnabled && activeWaypoints.isNotEmpty()

        // ---------------------------------------------------------------- COMBATE
        if (lockedTarget != null) {
            hadAnyLockedTarget = true
            lastAnyLockedDist = lockedTarget.dist
            lockLostSince = 0L
            lastCombatTime = now
            noAnyTargetSince = 0L

            // 1) Se já está colado (melee), fica atacando e atualiza progresso
            if (lockedTarget.dist <= tileSize * 1.65f) {
                lastAnyProgressTime = now
                bestAnyDist = lockedTarget.dist
                onStatusChanged("Auto Atk: atacando alvo!")
                return
            }

            // Só conta progresso se a distância REAL até o alvo diminuiu
            if (lockedTarget.dist < bestAnyDist - tileSize * 0.25f) {
                lastAnyProgressTime = now
                bestAnyDist = lockedTarget.dist
            } else if (bestAnyDist == Float.MAX_VALUE) {
                bestAnyDist = lockedTarget.dist
            }

            // 2) Se Perseguir está calibrado e desligado, liga Perseguir primeiro
            if (hasChaseCalibrated && !chaseOn && now - lastChaseTapTime >= 2200L && canTap(now)) {
                tapChaseButton(frame, now)
                onStatusChanged("Auto Atk: ligando Perseguir...")
                return
            }

            val behindFence = hasFenceBetween(frame, charX, charY, lockedTarget.x, lockedTarget.y, tileSize)

            // 3) Se o boneco não está chegando perto após 850ms, anda para um chão LIVRE ao lado do bicho
            if (!behindFence && now - lastAnyProgressTime >= 850L && now - lastApproachWalkTime >= 900L && canTap(now)) {
                val walkPt = findAdjacentWalkTile(frame, charX, charY, lockedTarget.x, lockedTarget.y, tileSize)
                if (walkPt != null) {
                    tapMap(now, walkPt.x, walkPt.y, jitter = 3f)
                    lastApproachWalkTime = now
                    onStatusChanged("Auto Atk: andando até o alvo...")
                    return
                }
            }

            // 4) Alvo atrás de cerca sem progresso (> 2.1s) ou travado (> 3.2s): blacklist e troca
            val stuckLimit = if (behindFence) 2100L else 3200L
            if (now - lastAnyProgressTime > stuckLimit && canTap(now)) {
                blacklistSpot(lockedTarget.x, lockedTarget.y, now + 5000L)
                hadAnyLockedTarget = false
                lastAnyProgressTime = now
                bestAnyDist = Float.MAX_VALUE
                val alt = findNearestCreatureByHpBar(frame, charX, charY, tileSize, allowBlocked = !routeOn)
                if (alt != null) {
                    tapMap(now, alt.x, alt.y, jitter = 3f)
                    lastAutoAtkTapTime = now
                    onStatusChanged("Auto Atk: trocando para alvo livre!")
                } else {
                    tapAttackTargetButton(frame, now)
                    lastAutoAtkTapTime = now
                    onStatusChanged("Auto Atk: alvo bloqueado, trocando...")
                }
                if (routeOn) resumeRouteAfterCombat(now)
                return
            }

            onStatusChanged(if (behindFence) "Auto Atk: contornando cerca..." else "Auto Atk: perseguindo alvo...")
            return
        }

        // ---------------------------------------------------------------- FIM DE LUTA
        if (hadAnyLockedTarget) {
            if (lockLostSince == 0L) lockLostSince = now
            // Debounce: o mira vermelha pode piscar por 1 frame; só confirma se sumiu de verdade
            if (now - lockLostSince < killConfirmMs) return

            val died = lastAnyLockedDist <= tileSize * 3.0f
            hadAnyLockedTarget = false
            lastAnyLockedDist = Float.MAX_VALUE
            bestAnyDist = Float.MAX_VALUE
            lockLostSince = 0L
            lastCombatTime = now
            if (died) {
                lastKillTime = now
                onTaskKill("autoatk")
                onStatusChanged("Auto Atk: alvo abatido ✓")
            }
            // Retoma a rota exatamente de onde parou (sem pular waypoint por causa do tempo de luta)
            if (routeOn) resumeRouteAfterCombat(now)
        }

        if (now - lastAutoAtkTapTime < 350L) return

        if (hasChaseCalibrated && !chaseOn && now - lastChaseTapTime >= 2200L && canTap(now)) {
            tapChaseButton(frame, now)
            onStatusChanged("Auto Atk: ligando Perseguir...")
            return
        }

        // ---------------------------------------------------------------- PROCURA ALVO
        // Com rota ligada só briga com quem dá pra alcançar (criatura atrás de cerca não prende o bot)
        val nearby = findNearestCreatureByHpBar(frame, charX, charY, tileSize, allowBlocked = !routeOn)
        if (nearby != null) {
            if (canTap(now)) {
                tapMap(now, nearby.x, nearby.y, jitter = 3f)
                lastAutoAtkTapTime = now
                lastAnyProgressTime = now
                lastApproachWalkTime = 0L
                bestAnyDist = nearby.dist
                noAnyTargetSince = 0L
                onStatusChanged("Auto Atk: travando alvo!")
            }
            // Tem criatura na tela: nunca sai andando pela rota
            return
        }

        // Logo depois de matar, espera um instante pelo próximo bicho antes de andar
        if (now - lastKillTime < postKillGraceMs) {
            onStatusChanged("Auto Atk: procurando próximo alvo...")
            return
        }

        if (noAnyTargetSince == 0L) noAnyTargetSince = now

        // ---------------------------------------------------------------- SEM CRIATURA: ROTA
        if (routeOn) {
            // Espada só de vez em quando (cobre bicho cuja barra não foi detectada) para não travar o caminhar
            if (now - lastAutoAtkTapTime >= idleSwordIntervalWpMs && canTap(now)) {
                tapAttackTargetButton(frame, now)
                lastAutoAtkTapTime = now
                return
            }
            handleWaypointStep(frame, now, cameraMoved)
            return
        }

        // ---------------------------------------------------------------- SEM ROTA: espada puxa alvo próximo
        if (now - lastAutoAtkTapTime >= idleSwordIntervalMs && canTap(now)) {
            tapAttackTargetButton(frame, now)
            lastAutoAtkTapTime = now
            lastAnyProgressTime = now
            lastApproachWalkTime = 0L
            bestAnyDist = Float.MAX_VALUE
            onStatusChanged("Auto Atk: buscando alvo...")
        }
    }

    /**
     * Encontra um quadrado de chão LIVRE (sem cerca, sem água, sem sombra de árvore)
     * imediatamente ao lado do alvo travado para aproximar o personagem sem destravar.
     */
    private fun findAdjacentWalkTile(
        frame: Bitmap,
        charX: Float,
        charY: Float,
        targetX: Float,
        targetY: Float,
        tileSize: Float
    ): PointF? {
        val w = frame.width
        val h = frame.height
        val dx = charX - targetX
        val dy = charY - targetY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)
        val ux = dx / dist
        val uy = dy / dist

        val angles = floatArrayOf(0f, 0.78f, -0.78f, 1.57f, -1.57f, 2.35f, -2.35f)
        for (ang in angles) {
            val cosA = kotlin.math.cos(ang.toDouble()).toFloat()
            val sinA = kotlin.math.sin(ang.toDouble()).toFloat()
            val rx = ux * cosA - uy * sinA
            val ry = ux * sinA + uy * cosA
            val wx = (targetX + rx * tileSize * 0.98f).coerceIn(w * 0.12f, w * 0.86f)
            val wy = (targetY + ry * tileSize * 0.98f).coerceIn(h * 0.12f, h * 0.82f)
            if (isInsideUiExclusion(wx, wy, w, h)) continue
            val p = frame.getPixel(wx.toInt(), wy.toInt())
            if (isWater(p) || isWoodenFence(p) || isTreeShadowOrDark(p)) continue
            if (hasFenceBetween(frame, charX, charY, wx, wy, tileSize)) continue
            return PointF(wx, wy)
        }
        return null
    }

    private fun findAnyLockedTarget(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): AnyTarget? {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (w * 0.08f).toInt()
        val endX = (w * 0.90f).toInt()
        val startY = (h * 0.06f).toInt()
        val endY = (h * 0.86f).toInt()

        var best: AnyTarget? = null
        val step = (tileSize * 0.14f).toInt().coerceIn(6, 12)
        val edgeSpan = (tileSize * 0.30f).toInt().coerceIn(10, 28)
        val edgeStep = (edgeSpan / 5).coerceAtLeast(2)

        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                if (!isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) {
                    if (isTargetRed(bitmap.getPixel(x, y))) {
                        var horiz = 0
                        var dx = -edgeSpan
                        while (dx <= edgeSpan) {
                            val px = (x + dx).coerceIn(0, w - 1)
                            if (isTargetRed(bitmap.getPixel(px, y))) horiz++
                            dx += edgeStep
                        }
                        if (horiz >= 6) {
                            val cx = x.toFloat()
                            val cy = (y - tileSize * 0.45f).coerceIn(h * 0.06f, h * 0.85f)
                            val dist = hypot((cx - charX).toDouble(), (cy - charY).toDouble()).toFloat()
                            if (dist >= tileSize * 0.40f && hasTrueRedTargetBox(bitmap, cx.toInt(), cy.toInt(), tileSize)) {
                                if (best == null || dist < best.dist) {
                                    best = AnyTarget(cx, cy, dist, isLocked = true)
                                }
                            }
                        }
                    }
                }
                x += step
            }
            y += step
        }
        return best
    }

    /**
     * Detecta qualquer criatura próxima na tela pela barra de vida / nome verde-vivo,
     * amarelo ou vermelho do Kakele, escalando automaticamente pela resolução (tileSize).
     */
    private fun findNearestCreatureByHpBar(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float,
        allowBlocked: Boolean = true
    ): AnyTarget? {
        val w = bitmap.width
        val h = bitmap.height
        val radiusX = (tileSize * 5.8f).toInt()
        val radiusY = (tileSize * 4.4f).toInt()

        val startX = (charX.toInt() - radiusX).coerceAtLeast((w * 0.08f).toInt())
        val endX = (charX.toInt() + radiusX).coerceAtMost((w * 0.90f).toInt())
        val startY = (charY.toInt() - radiusY).coerceAtLeast((h * 0.10f).toInt())
        val endY = (charY.toInt() + radiusY).coerceAtMost((h * 0.86f).toInt())

        val stepY = (tileSize * 0.06f).toInt().coerceIn(3, 6)
        val stepX = (tileSize * 0.09f).toInt().coerceIn(4, 10)
        val halfBar = (tileSize * 0.22f).toInt().coerceIn(8, 26)
        val barStep = (halfBar / 4).coerceAtLeast(2)
        val outlineOff = (tileSize * 0.07f).toInt().coerceIn(2, 7)

        var bestOpen: AnyTarget? = null
        var bestBlocked: AnyTarget? = null

        var y = startY
        while (y < endY) {
            var x = startX
            while (x < endX) {
                if (!isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) {
                    val p = bitmap.getPixel(x, y)
                    if (isMonsterHpBarPixel(p)) {
                        var barHits = 0
                        var dx = -halfBar
                        while (dx <= halfBar) {
                            val px = (x + dx).coerceIn(0, w - 1)
                            if (isMonsterHpBarPixel(bitmap.getPixel(px, y))) barHits++
                            dx += barStep
                        }
                        if (barHits >= 5) {
                            val topDark = isDarkOutline(bitmap.getPixel(x, (y - outlineOff).coerceAtLeast(0))) ||
                                isDarkOutline(bitmap.getPixel(x, (y - 2).coerceAtLeast(0)))
                            val botDark = isDarkOutline(bitmap.getPixel(x, (y + outlineOff).coerceAtMost(h - 1))) ||
                                isDarkOutline(bitmap.getPixel(x, (y + 2).coerceAtMost(h - 1)))
                            if (topDark || botDark) {
                                val tx = x.toFloat()
                                val ty = (y + tileSize * 0.60f).coerceAtMost(h * 0.86f)
                                val dist = hypot((tx - charX).toDouble(), (ty - charY).toDouble()).toFloat()
                                val isPlayerBar = abs(tx - charX) < tileSize * 0.75f &&
                                    y < charY && y > charY - tileSize * 1.45f
                                if (!isPlayerBar && dist >= tileSize * 0.65f && !isSpotBlacklisted(tx, ty, tileSize)) {
                                    val behind = hasFenceBetween(bitmap, charX, charY, tx, ty, tileSize)
                                    if (!behind) {
                                        if (bestOpen == null || dist < bestOpen.dist) {
                                            bestOpen = AnyTarget(tx, ty, dist, isLocked = false)
                                        }
                                    } else {
                                        if (bestBlocked == null || dist < bestBlocked.dist) {
                                            bestBlocked = AnyTarget(tx, ty, dist, isLocked = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                x += stepX
            }
            y += stepY
        }
        return if (allowBlocked) bestOpen ?: bestBlocked else bestOpen
    }

    private fun isMonsterHpBarPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Verde vivo real da barra de vida do Kakele (~RGB 25,200,23 — não confunde com grama)
        val brightHpGreen = g >= 165 && r <= 60 && b <= 60 && (g - r) >= 115 && (g - b) >= 115
        // Vermelho puro de barra de vida baixa
        val brightHpRed = r >= 195 && g <= 50 && b <= 50 && (r - g) >= 135
        // Amarelo puro de barra de vida média
        val brightHpYellow = r >= 200 && g >= 180 && b <= 55
        return brightHpGreen || brightHpRed || brightHpYellow
    }

    private fun isDarkOutline(pixel: Int): Boolean {
        return Color.red(pixel) < 55 && Color.green(pixel) < 55 && Color.blue(pixel) < 55
    }

    private fun tapAttackTargetButton(frame: Bitmap, now: Long) {
        // Espada azul do lado direito (padrão 0.818w, 0.604h medido direto do Kakele)
        val pt = resolveButtonPosition(frame, "attackBtn", now, 0.818f, 0.637f)
        tapUiButton(now, pt.x, pt.y)
    }

    /**
     * Índice do próximo waypoint (loop ou vai-e-volta). Devolve (novoIndice, novaDirecao).
     */
    private fun stepIndex(idx: Int, dir: Int): Pair<Int, Int> {
        val n = activeWaypoints.size
        if (n <= 1) return Pair(0, 1)
        if (!waypointPingPong) return Pair((idx + 1) % n, 1)
        var d = if (dir >= 0) 1 else -1
        var nxt = idx + d
        if (nxt < 0 || nxt >= n) {
            d = -d
            nxt = idx + d
        }
        return Pair(nxt, d)
    }

    private fun gotoWaypoint(newIdx: Int, newDir: Int, now: Long, fromIdx: Int = currentWpIndex) {
        if (fromIdx != newIdx) prevWpIndex = fromIdx
        currentWpIndex = newIdx
        wpDirection = newDir
        wpStartedAt = now
        wpTotalStartedAt = now
        wpNotFoundCount = 0
        wpStuckFrames = 0
        wpGuidedSteps = 0
        wpBestDistMm = Float.MAX_VALUE
    }

    /**
     * Retorna o vetor unitário esperado (ux, uy) no minimapa indo de fromIdx até toIdx,
     * usando o deslocamento gravado entre pontos consecutivos.
     */
    private fun getExpectedDirection(fromIdx: Int, toIdx: Int): PointF? {
        val n = activeWaypoints.size
        if (fromIdx !in 0 until n || toIdx !in 0 until n) return null
        var vx = 0f
        var vy = 0f
        if (toIdx == fromIdx - 1) {
            // Indo de trás para frente (ex.: WP6 → WP5): usa o vetor gravado em WP6 apontando para WP5
            val wp = activeWaypoints[fromIdx]
            if (!wp.hasPrevVec) return null
            vx = wp.dxPrev
            vy = wp.dyPrev
        } else if (toIdx == fromIdx + 1) {
            // Indo para frente (ex.: WP5 → WP6): inverte o vetor gravado em WP6
            val wp = activeWaypoints[toIdx]
            if (!wp.hasPrevVec) return null
            vx = -wp.dxPrev
            vy = -wp.dyPrev
        } else {
            return null
        }
        val len = hypot(vx.toDouble(), vy.toDouble()).toFloat()
        if (len < 0.08f) return null
        return PointF(vx / len, vy / len)
    }

    private fun advanceWaypoint(now: Long) {
        val n = activeWaypoints.size
        if (n == 0) return
        val s = stepIndex(currentWpIndex % n, wpDirection)
        gotoWaypoint(s.first, s.second, now)
    }

    /** Chamado quando uma luta termina: zera os relógios do waypoint atual para ele não "estourar" por causa da luta. */
    private fun resumeRouteAfterCombat(now: Long) {
        wpStartedAt = now
        wpTotalStartedAt = now
        wpStuckFrames = 0
        wpNotFoundCount = 0
        wpGuidedSteps = 0
        wpBestDistMm = Float.MAX_VALUE
        nextWpReadyTime = now + 350L
    }

    /**
     * Executa o percurso de Waypoints por posição exata no Minimapa:
     * - Varre estritamente DENTRO do quadrado do minimapa (nunca lê o mapa do jogo fora dele).
     * - Ao ligar, detecta em qual ponto você está e avança para o próximo em ordem (loop ou vai-e-volta).
     * - Timeout por FALTA DE PROGRESSO (não por tempo total): enquanto chega mais perto, o ponto não expira.
     * - Se perder a rota (ex.: foi puxado por um monstro), procura TODOS os waypoints e volta pelo mais próximo.
     */
    private fun handleWaypointStep(frame: Bitmap, now: Long, cameraMoved: Boolean) {
        if (activeWaypoints.isEmpty()) return
        if (now < nextWpReadyTime) return
        if (!canTap(now)) return

        val w = frame.width
        val h = frame.height
        val tileSize = h * 0.105f
        val charX = w * 0.50f
        val charY = h * 0.50f
        val mmCenter = getMinimapCenter(w, h)
        val n = activeWaypoints.size

        // Patch 0.030w x 0.062h captura cercas, telhados, lago e árvores ao redor com 0% de falso positivo em grama
        val patchW = (w * 0.030f).toInt().coerceIn(22, 88)
        val patchH = (h * 0.062f).toInt().coerceIn(22, 88)
        val searchHalfW = (w * 0.038f).toInt().coerceIn(28, 112)
        val searchHalfH = (h * 0.080f).toInt().coerceIn(28, 118)
        val tolX = (w * 0.0110f).coerceAtLeast(6f)
        val tolY = (h * 0.0200f).coerceAtLeast(7f)

        fun isAtPoint(pt: PointF, k: Float = 1.25f): Boolean =
            abs(pt.x - mmCenter.x) <= tolX * k && abs(pt.y - mmCenter.y) <= tolY * k

        fun dirTag(): String = if (wpDirection >= 0) "▶" else "◀"

        // 1) Inicialização inteligente: escolhe o WP pelo melhor casamento visual real (MAD baixo + sNCC alto)
        if (!wpInitialized) {
            wpInitialized = true
            var bestIdx = -1
            var bestScore = Float.MAX_VALUE
            var bestPt: PointF? = null
            for (i in activeWaypoints.indices) {
                val m = findMinimapWaypoint(
                    frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                    activeWaypoints[i].tpl, expectedDir = null, minNcc = 0.50f, maxMad = 18.5f
                )
                if (m != null) {
                    val dNorm = hypot((m.point.x - mmCenter.x).toDouble(), (m.point.y - mmCenter.y).toDouble()).toFloat() /
                        searchHalfW.toFloat().coerceAtLeast(1f)
                    val score = m.mad + (1f - m.ncc) * 14f + dNorm * 3.5f
                    if (score < bestScore) {
                        bestScore = score
                        bestIdx = i
                        bestPt = m.point
                    }
                }
            }
            if (bestIdx >= 0 && bestPt != null) {
                var initDir = 1
                if (waypointPingPong && n > 1) {
                    if (bestIdx == n - 1) {
                        initDir = -1
                    } else if (bestIdx == 0) {
                        initDir = 1
                    } else {
                        val nextM = findMinimapWaypoint(
                            frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                            activeWaypoints[bestIdx + 1].tpl, getExpectedDirection(bestIdx, bestIdx + 1)
                        )
                        val prevM = findMinimapWaypoint(
                            frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                            activeWaypoints[bestIdx - 1].tpl, getExpectedDirection(bestIdx, bestIdx - 1)
                        )
                        initDir = when {
                            nextM == null && prevM != null -> -1
                            nextM != null && prevM == null -> 1
                            nextM != null && prevM != null && prevM.mad + 2f < nextM.mad -> -1
                            else -> 1
                        }
                    }
                }
                if (isAtPoint(bestPt)) {
                    val s = stepIndex(bestIdx, initDir)
                    gotoWaypoint(s.first, s.second, now, fromIdx = bestIdx)
                } else {
                    gotoWaypoint(bestIdx, initDir, now, fromIdx = bestIdx)
                }
                onStatusChanged("WP inicial (${dirTag()}) → WP ${currentWpIndex + 1}/$n")
            }
        }

        var idx = currentWpIndex % n
        if (wpStartedAt == 0L) wpStartedAt = now
        if (wpTotalStartedAt == 0L) wpTotalStartedAt = now

        val expectedDir = getExpectedDirection(prevWpIndex, idx)
        var match = findMinimapWaypoint(
            frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
            activeWaypoints[idx].tpl, expectedDir, minNcc = 0.50f, maxMad = 18.5f
        )

        // Timeout SÓ avança se o alvo atual estava visível mas bloqueado; se estiver perdido, tenta recuperar a rota!
        if (match != null && (now - wpStartedAt > wpNoProgressTimeoutMs || now - wpTotalStartedAt > wpHardTimeoutMs)) {
            advanceWaypoint(now)
            onStatusChanged("WP ${idx + 1} bloqueado → WP ${currentWpIndex + 1} (${dirTag()})")
            return
        }

        // 2) Alvo atual não encontrado com confiança no minimapa:
        //    Olha os próximos 2 pontos na direção atual; se não achar, faz varredura rigorosa de TODA a rota.
        //    Nunca anda às cegas para área fora da rota (evita ir parar nos lobos/ursos!).
        if (match == null) {
            wpNotFoundCount++

            if (n > 1) {
                var aIdx = idx
                var aDir = wpDirection
                for (k in 1..minOf(2, n - 1)) {
                    val prevA = aIdx
                    val s = stepIndex(aIdx, aDir)
                    aIdx = s.first
                    aDir = s.second
                    val altMatch = findMinimapWaypoint(
                        frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                        activeWaypoints[aIdx].tpl, getExpectedDirection(prevA, aIdx),
                        minNcc = 0.52f, maxMad = 18.0f
                    )
                    if (altMatch != null) {
                        if (isAtPoint(altMatch.point)) {
                            val nx = stepIndex(aIdx, aDir)
                            gotoWaypoint(nx.first, nx.second, now, fromIdx = aIdx)
                            onStatusChanged("No WP ${aIdx + 1} → WP ${currentWpIndex + 1} (${dirTag()})")
                            return
                        } else {
                            gotoWaypoint(aIdx, aDir, now, fromIdx = prevA)
                            match = altMatch
                            idx = aIdx
                            onStatusChanged("Seguindo para WP ${aIdx + 1}/$n (${dirTag()})")
                            break
                        }
                    }
                }
            }

            // Também checa 1 WP para trás (ex.: monstro te empurrou ou desviou de parede) antes de varrer a rota inteira
            if (match == null && n > 1) {
                val backIdx = (idx - wpDirection).let { b ->
                    if (waypointPingPong) b.coerceIn(0, n - 1) else ((b % n) + n) % n
                }
                if (backIdx != idx) {
                    val backMatch = findMinimapWaypoint(
                        frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                        activeWaypoints[backIdx].tpl, expectedDir = null, minNcc = 0.56f, maxMad = 17.5f
                    )
                    if (backMatch != null && !isAtPoint(backMatch.point)) {
                        gotoWaypoint(backIdx, wpDirection, now, fromIdx = idx)
                        match = backMatch
                        idx = backIdx
                        onStatusChanged("Voltando ao WP ${backIdx + 1}/$n (${dirTag()})")
                    }
                }
            }

            // Recuperação completa SÓ depois de 5 tentativas sem achar vizinhos (evita pular entre corredores parecidos!)
            if (match == null && wpNotFoundCount >= 5 && now - lastWpFullScanTime >= 1600L) {
                lastWpFullScanTime = now
                var bi = -1
                var bScore = Float.MAX_VALUE
                var bm: MinimapMatch? = null
                for (i in activeWaypoints.indices) {
                    if (i == idx) continue
                    val m = findMinimapWaypoint(
                        frame, mmCenter, patchW, patchH, searchHalfW, searchHalfH,
                        activeWaypoints[i].tpl, expectedDir = null, minNcc = 0.68f, maxMad = 14.5f
                    )
                    if (m != null) {
                        val dNorm = hypot((m.point.x - mmCenter.x).toDouble(), (m.point.y - mmCenter.y).toDouble()).toFloat() /
                            searchHalfW.toFloat().coerceAtLeast(1f)
                        val idxDist = abs(i - idx).toFloat()
                        val score = m.mad + (1f - m.ncc) * 16f + dNorm * 3.5f + idxDist * 0.45f
                        if (score < bScore) {
                            bScore = score
                            bi = i
                            bm = m
                        }
                    }
                }
                if (bi >= 0 && bm != null) {
                    val recDir = if (waypointPingPong && bi == n - 1) -1 else if (waypointPingPong && bi == 0) 1 else wpDirection
                    if (isAtPoint(bm.point)) {
                        val s = stepIndex(bi, recDir)
                        gotoWaypoint(s.first, s.second, now, fromIdx = bi)
                        onStatusChanged("Rota no WP ${bi + 1} → WP ${currentWpIndex + 1} (${dirTag()})")
                        return
                    } else {
                        gotoWaypoint(bi, recDir, now, fromIdx = idx)
                        match = bm
                        idx = bi
                        onStatusChanged("Rota retomada → WP ${bi + 1}/$n (${dirTag()})")
                    }
                }
            }

            // Apenas 1 único passo curto guiado (caso tenha ficado 1 tile fora da borda do minimapa)
            if (match == null && expectedDir != null && wpGuidedSteps < 1) {
                wpGuidedSteps++
                val tx = (charX + expectedDir.x * tileSize * 1.4f).coerceIn(w * 0.14f, w * 0.84f)
                val ty = (charY + expectedDir.y * tileSize * 1.4f).coerceIn(h * 0.14f, h * 0.80f)
                if (!isInsideUiExclusion(tx, ty, w, h)) {
                    tapMap(now, tx, ty, jitter = 2f)
                    nextWpReadyTime = now + 850L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): aproximando...")
                    return
                }
            }

            if (match == null) {
                onStatusChanged("Fora da rota (aproxime-se de um WP)")
                nextWpReadyTime = now + 700L
                return
            }
        }

        wpNotFoundCount = 0
        wpGuidedSteps = 0
        val found = match.point
        val dx = found.x - mmCenter.x
        val dy = found.y - mmCenter.y

        // 3) Chegou no ponto salvo!
        if (abs(dx) <= tolX && abs(dy) <= tolY) {
            advanceWaypoint(now)
            nextWpReadyTime = now + 220L
            onStatusChanged("WP ${idx + 1}/$n ✓ → WP ${currentWpIndex + 1} (${dirTag()})")
            return
        }

        val distMm = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)

        if (distMm < wpBestDistMm - 2.0f) {
            wpBestDistMm = distMm
            wpStartedAt = now
        }

        if (!cameraMoved) wpStuckFrames++ else wpStuckFrames = 0

        val ux = dx / distMm
        val uy = dy / distMm

        val arrow = when {
            abs(ux) >= abs(uy) && ux > 0f -> "➡"
            abs(ux) >= abs(uy) -> "⬅"
            uy > 0f -> "⬇"
            else -> "⬆"
        }

        // 4) Navegação UNIVERSAL (funciona em QUALQUER bioma: neve, areia, caverna, pântano, pedra, grama...)
        //    Aprende a cor real do piso atual lendo o chão imediatamente ao redor dos pés do personagem.
        val floorPalette = sampleCurrentFloorColors(frame, charX, charY, tileSize)
        val approxTiles = distMm / (searchHalfW.toFloat() * 0.13f).coerceAtLeast(4f)
        val baseStep = approxTiles.coerceIn(1.0f, 3.0f)

        // Modo desvio só entra após 2 frames seguidos sem a câmera mexer
        if (wpStuckFrames >= 2) {
            val sideSign = if (wpStuckFrames % 2 == 0) 1f else -1f
            val detourAngles = floatArrayOf(0.55f * sideSign, -0.55f * sideSign, 1.05f * sideSign, -1.05f * sideSign)
            for (ang in detourAngles) {
                val cosA = kotlin.math.cos(ang.toDouble()).toFloat()
                val sinA = kotlin.math.sin(ang.toDouble()).toFloat()
                val rx = ux * cosA - uy * sinA
                val ry = ux * sinA + uy * cosA
                val tx = (charX + rx * tileSize * 1.40f).coerceIn(w * 0.14f, w * 0.84f)
                val ty = (charY + ry * tileSize * 1.40f).coerceIn(h * 0.14f, h * 0.78f)
                if (!isInsideUiExclusion(tx, ty, w, h) && isUniversalWalkableTile(frame, tx.toInt(), ty.toInt(), floorPalette)) {
                    tapMap(now, tx, ty, jitter = 2f)
                    nextWpReadyTime = now + 780L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): desviando $arrow")
                    return
                }
            }
            // Fallback por D-Pad (100% independente de cor ou piso)
            val dir = if (wpStuckFrames >= 4) {
                if (abs(ux) >= abs(uy)) { if (uy >= 0f) "D" else "U" } else { if (ux >= 0f) "R" else "L" }
            } else {
                if (abs(ux) >= abs(uy)) { if (ux > 0f) "R" else "L" } else { if (uy > 0f) "D" else "U" }
            }
            val pt = getTouchpadTarget(dir, w, h)
            onTap(pt.x, pt.y, 420L)
            lastTapTime = now
            nextWpReadyTime = now + 660L
            if (wpStuckFrames >= 5) wpStuckFrames = 0
            onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow (pad)")
            return
        }

        // Tier 1: Clica em um quadrado que combina com o piso real atual da hunt (evita paredes/obstáculos automaticamente)
        val angleList = floatArrayOf(0f, 0.35f, -0.35f, 0.65f, -0.65f)
        val scales = if (baseStep > 1.7f) floatArrayOf(1.0f, 0.62f) else floatArrayOf(1.0f)

        for (sc in scales) {
            val curStep = (baseStep * sc).coerceAtLeast(1.0f)
            for (ang in angleList) {
                val cosA = kotlin.math.cos(ang.toDouble()).toFloat()
                val sinA = kotlin.math.sin(ang.toDouble()).toFloat()
                val rx = ux * cosA - uy * sinA
                val ry = ux * sinA + uy * cosA
                val tx = (charX + rx * tileSize * curStep).coerceIn(w * 0.14f, w * 0.84f)
                val ty = (charY + ry * tileSize * curStep).coerceIn(h * 0.14f, h * 0.80f)
                if (!isInsideUiExclusion(tx, ty, w, h) && isUniversalWalkableTile(frame, tx.toInt(), ty.toInt(), floorPalette)) {
                    tapMap(now, tx, ty, jitter = 3f)
                    nextWpReadyTime = now + 780L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow")
                    return
                }
            }
        }

        // Tier 2: Transição entre pisos diferentes (ex.: ponte, escada, mudança de bioma):
        //         clica direto na direção do waypoint fora do HUD/UI e fora do preto vazio absoluto,
        //         usando o próprio pathfinding ("Caminhar ao Clicar") do Kakele.
        for (fbStep in floatArrayOf(baseStep.coerceAtMost(2.2f), 1.15f)) {
            val fx = (charX + ux * tileSize * fbStep).coerceIn(w * 0.14f, w * 0.84f)
            val fy = (charY + uy * tileSize * fbStep).coerceIn(h * 0.14f, h * 0.80f)
            if (!isInsideUiExclusion(fx, fy, w, h)) {
                val fp = frame.getPixel(fx.toInt(), fy.toInt())
                if (!isPureVoidBlack(fp) && !isTargetRed(fp)) {
                    tapMap(now, fx, fy, jitter = 3f)
                    nextWpReadyTime = now + 780L
                    onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow")
                    return
                }
            }
        }

        // Tier 3: Se o HUD cobrir todos os cliques na direção, anda pelo D-Pad
        val dir = if (abs(ux) >= abs(uy)) {
            if (ux > 0f) "R" else "L"
        } else {
            if (uy > 0f) "D" else "U"
        }
        val pt = getTouchpadTarget(dir, w, h)
        onTap(pt.x, pt.y, 380L)
        lastTapTime = now
        nextWpReadyTime = now + 660L
        onStatusChanged("WP ${idx + 1}/$n (${dirTag()}): $arrow (pad)")
    }

    /**
     * Amostra automaticamente as cores do piso real ao redor dos pés do personagem.
     * Como o boneco está sempre sobre chão caminhável, isso funciona em qualquer hunt sem cadastrar cores.
     */
    private fun sampleCurrentFloorColors(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val samples = IntArray(16)
        var count = 0
        val radii = floatArrayOf(0.75f, 1.05f)
        val dirs = arrayOf(
            Pair(1f, 0f), Pair(-1f, 0f), Pair(0f, 1f), Pair(0f, -1f),
            Pair(0.71f, 0.71f), Pair(-0.71f, 0.71f), Pair(0.71f, -0.71f), Pair(-0.71f, -0.71f)
        )
        for (rMul in radii) {
            val dist = tileSize * rMul
            for ((dx, dy) in dirs) {
                val sx = (charX + dx * dist).toInt().coerceIn(0, w - 1)
                val sy = (charY + dy * dist).toInt().coerceIn(0, h - 1)
                if (isInsideUiExclusion(sx.toFloat(), sy.toFloat(), w, h)) continue
                val p = bitmap.getPixel(sx, sy)
                if (isPureVoidBlack(p) || isTargetRed(p)) continue
                samples[count++] = p
            }
        }
        return if (count == samples.size) samples else samples.copyOf(count)
    }

    private fun isPureVoidBlack(pixel: Int): Boolean {
        return Color.red(pixel) < 14 && Color.green(pixel) < 14 && Color.blue(pixel) < 14
    }

    /**
     * Verifica se o quadrado (x, y) pertence ao mesmo tipo de piso onde o personagem está pisando agora.
     * Se pelo menos 3 dos 5 pontos do quadrado combinarem com a paleta do chão atual, é chão caminhável
     * em qualquer bioma (neve, areia, caverna, pedra, pântano, madeira, grama, gelo).
     */
    private fun isUniversalWalkableTile(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        floorPalette: IntArray
    ): Boolean {
        if (floorPalette.size < 4) return !isPureVoidBlack(bitmap.getPixel(x.coerceIn(0, bitmap.width - 1), y.coerceIn(0, bitmap.height - 1)))
        val w = bitmap.width
        val h = bitmap.height
        val checks = arrayOf(
            intArrayOf(0, 0),
            intArrayOf(-12, 0),
            intArrayOf(12, 0),
            intArrayOf(0, -12),
            intArrayOf(0, 12)
        )
        var floorHits = 0
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isPureVoidBlack(p) || isTargetRed(p)) return false
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            // Precisa combinar com pelo menos 3 amostras do anel ao redor dos pés (filtra paredes/obstáculos)
            var matchCount = 0
            for (s in floorPalette) {
                val diff = abs(r - Color.red(s)) + abs(g - Color.green(s)) + abs(b - Color.blue(s))
                if (diff <= 66) {
                    matchCount++
                    if (matchCount >= 3) break
                }
            }
            if (matchCount >= 3) floorHits++
        }
        return floorHits >= 3
    }

    /**
     * Procura o recorte 10x10 do waypoint no minimapa usando:
     * 1) MAD (erro de cor por pixel) +
     * 2) Correlação Espacial Normalizada por canal (sNCC) — rejeita 100% de falsos positivos em grama lisa!
     * Nunca aplica penalidade destrutiva de direção (para não cegar o bot após desviar de uma árvore).
     */
    private fun findMinimapWaypoint(
        frame: Bitmap,
        mmCenter: PointF,
        patchW: Int,
        patchH: Int,
        searchHalfW: Int,
        searchHalfH: Int,
        tpl: IntArray,
        expectedDir: PointF? = null,
        minNcc: Float = 0.50f,
        maxMad: Float = 18.5f
    ): MinimapMatch? {
        if (tpl.size != mmGrid * mmGrid) return null
        var sumLum = 0L
        for (p in tpl) {
            sumLum += (((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)) / 3
        }
        if ((sumLum / tpl.size) < 8L) return null

        val w = frame.width
        val h = frame.height

        val boxX0 = (mmCenter.x.toInt() - searchHalfW).coerceAtLeast(0)
        val boxY0 = (mmCenter.y.toInt() - searchHalfH).coerceAtLeast(0)
        val boxX1 = (mmCenter.x.toInt() + searchHalfW).coerceAtMost(w - 1)
        val boxY1 = (mmCenter.y.toInt() + searchHalfH).coerceAtMost(h - 1)
        val boxW = boxX1 - boxX0 + 1
        val boxH = boxY1 - boxY0 + 1
        if (boxW <= patchW + 4 || boxH <= patchH + 4) return null

        val pixels = IntArray(boxW * boxH)
        frame.getPixels(pixels, 0, boxW, boxX0, boxY0, boxW, boxH)

        val stepX = patchW.toFloat() / mmGrid.toFloat()
        val stepY = patchH.toFloat() / mmGrid.toFloat()
        val halfPW = patchW / 2
        val halfPH = patchH / 2
        val scanStep = (boxW / 32).coerceIn(2, 4)
        val liveCenterX = (mmCenter.x.toInt() - boxX0).coerceIn(0, boxW - 1)
        val liveCenterY = (mmCenter.y.toInt() - boxY0).coerceIn(0, boxH - 1)
        val dotMaskR = (patchW * 0.14f).toInt().coerceIn(2, 8)

        val cR = IntArray(100)
        val cG = IntArray(100)
        val cB = IntArray(100)
        val tR = IntArray(100)
        val tG = IntArray(100)
        val tB = IntArray(100)

        fun evalMadAndNcc(localCx: Int, localCy: Int, computeNcc: Boolean): Pair<Float, Float> {
            val lx0 = localCx - halfPW
            val ly0 = localCy - halfPH
            var diff = 0L
            var count = 0
            var sumCR = 0L; var sumCG = 0L; var sumCB = 0L
            var sumTR = 0L; var sumTG = 0L; var sumTB = 0L

            for (gy in 0 until mmGrid) {
                val pyc = (ly0 + (gy + 0.5f) * stepY).toInt().coerceIn(1, boxH - 2)
                val py0 = (pyc - 1).coerceAtLeast(0)
                val py1 = (pyc + 1).coerceAtMost(boxH - 1)
                val row0 = py0 * boxW
                val rowC = pyc * boxW
                val row1 = py1 * boxW
                for (gx in 0 until mmGrid) {
                    if (gx in 4..5 && gy in 4..5) continue
                    val t = tpl[gy * mmGrid + gx]
                    val tr = (t shr 16) and 0xFF
                    val tg = (t shr 8) and 0xFF
                    val tb = t and 0xFF

                    val pxc = (lx0 + (gx + 0.5f) * stepX).toInt().coerceIn(1, boxW - 2)
                    // Ignora apenas o pontinho do jogador no centro real do minimapa ao vivo (permite neve branca!)
                    if (abs(pxc - liveCenterX) <= dotMaskR && abs(pyc - liveCenterY) <= dotMaskR) continue
                    val px0 = (pxc - 1).coerceAtLeast(0)
                    val px1 = (pxc + 1).coerceAtMost(boxW - 1)
                    val p1 = pixels[row0 + px0]
                    val p2 = pixels[row0 + px1]
                    val p3 = pixels[rowC + pxc]
                    val p4 = pixels[row1 + px0]
                    val p5 = pixels[row1 + px1]
                    val pr = (((p1 shr 16) and 0xFF) + ((p2 shr 16) and 0xFF) + ((p3 shr 16) and 0xFF) + ((p4 shr 16) and 0xFF) + ((p5 shr 16) and 0xFF)) / 5
                    val pg = (((p1 shr 8) and 0xFF) + ((p2 shr 8) and 0xFF) + ((p3 shr 8) and 0xFF) + ((p4 shr 8) and 0xFF) + ((p5 shr 8) and 0xFF)) / 5
                    val pb = ((p1 and 0xFF) + (p2 and 0xFF) + (p3 and 0xFF) + (p4 and 0xFF) + (p5 and 0xFF)) / 5

                    diff += abs(pr - tr) + abs(pg - tg) + abs(pb - tb)
                    if (computeNcc) {
                        cR[count] = pr; cG[count] = pg; cB[count] = pb
                        tR[count] = tr; tG[count] = tg; tB[count] = tb
                        sumCR += pr; sumCG += pg; sumCB += pb
                        sumTR += tr; sumTG += tg; sumTB += tb
                    }
                    count++
                }
            }
            if (count < 40) return Pair(999f, -1f)
            val mad = diff.toFloat() / (count * 3f)
            if (!computeNcc) return Pair(mad, 0f)

            val mCR = sumCR.toFloat() / count; val mCG = sumCG.toFloat() / count; val mCB = sumCB.toFloat() / count
            val mTR = sumTR.toFloat() / count; val mTG = sumTG.toFloat() / count; val mTB = sumTB.toFloat() / count
            var num = 0.0
            var denC = 0.0
            var denT = 0.0
            for (i in 0 until count) {
                val dcr = cR[i] - mCR; val dcg = cG[i] - mCG; val dcb = cB[i] - mCB
                val dtr = tR[i] - mTR; val dtg = tG[i] - mTG; val dtb = tB[i] - mTB
                num += (dcr * dtr + dcg * dtg + dcb * dtb).toDouble()
                denC += (dcr * dcr + dcg * dcg + dcb * dcb).toDouble()
                denT += (dtr * dtr + dtg * dtg + dtb * dtb).toDouble()
            }
            // Se tanto template quanto candidato são quase 100% lisos (sem nenhum detalhe), rejeita
            val minEnergy = count * 35.0
            if (denT < minEnergy || denC < minEnergy) {
                // Só aceita se o erro de cor for minúsculo (ex.: exatamente em cima do mesmo ponto)
                return Pair(mad, if (mad < 6.5f) 0.75f else 0f)
            }
            val ncc = (num / kotlin.math.sqrt(denC * denT)).toFloat()
            return Pair(mad, ncc)
        }

        fun tieBreakScore(localCx: Int, localCy: Int, mad: Float): Float {
            if (expectedDir == null) return mad
            val candDx = (boxX0 + localCx) - mmCenter.x
            val candDy = (boxY0 + localCy) - mmCenter.y
            val candDist = hypot(candDx.toDouble(), candDy.toDouble()).toFloat()
            if (candDist <= patchW * 0.45f) return mad
            val dot = (candDx / candDist) * expectedDir.x + (candDy / candDist) * expectedDir.y
            // Apenas leve desempatador (±1,2), nunca bloqueia um casamento real atrás/ao lado após desvio!
            return mad - dot * 1.2f
        }

        var bestScore = maxMad + 2f
        var bestLx = -1
        var bestLy = -1

        var ly = halfPH
        while (ly <= boxH - halfPH - 1) {
            var lx = halfPW
            while (lx <= boxW - halfPW - 1) {
                val (mad, _) = evalMadAndNcc(lx, ly, computeNcc = false)
                if (mad < maxMad + 3f) {
                    val sc = tieBreakScore(lx, ly, mad)
                    if (sc < bestScore) {
                        bestScore = sc
                        bestLx = lx
                        bestLy = ly
                    }
                }
                lx += scanStep
            }
            ly += scanStep
        }

        if (bestLx < 0) return null

        var refX = bestLx
        var refY = bestLy
        var bestMad = 999f
        var bestNcc = -1f
        for (dy in -scanStep..scanStep step 1) {
            for (dx in -scanStep..scanStep step 1) {
                val nx = (bestLx + dx).coerceIn(halfPW, boxW - halfPW - 1)
                val ny = (bestLy + dy).coerceIn(halfPH, boxH - halfPH - 1)
                val (mad, ncc) = evalMadAndNcc(nx, ny, computeNcc = true)
                if (mad < maxMad && ncc >= minNcc) {
                    val sc = tieBreakScore(nx, ny, mad) - ncc * 2.5f
                    val curBestSc = if (bestNcc < -0.5f) 9999f else (tieBreakScore(refX, refY, bestMad) - bestNcc * 2.5f)
                    if (sc < curBestSc) {
                        bestMad = mad
                        bestNcc = ncc
                        refX = nx
                        refY = ny
                    }
                }
            }
        }

        if (bestNcc < minNcc || bestMad >= maxMad) return null

        return MinimapMatch(PointF((boxX0 + refX).toFloat(), (boxY0 + refY).toFloat()), bestMad, bestNcc)
    }

    private fun handleReturnToPenViaMinimap(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        when (returnViaMapStep) {
            0 -> {
                if (lastPigAttackTime > 0L && now - lastPigAttackTime >= noPigReturnTimeoutMs) {
                    if (!canTap(now)) return true
                    tapUiButton(now, w * 0.955f, h * 0.145f)
                    returnViaMapStep = 1
                    returnViaMapTime = now
                    hadLockedTarget = false
                    confirmedRedBox = false
                    onStatusChanged("30s sem porco: abrindo mapa...")
                    return true
                }
                return false
            }

            1 -> {
                if (now - returnViaMapTime < 900L) return true
                if (!canTap(now)) return true

                val penCenter = findBrownPenCenterOnBigMap(frame)
                if (penCenter != null) {
                    tapUiButton(now, penCenter.x, penCenter.y)
                    onStatusChanged("Voltando ao chiqueirinho...")
                } else {
                    tapUiButton(now, w * 0.955f, h * 0.145f)
                    onStatusChanged("Chiqueirinho fora do mapa, patrulhando...")
                }

                returnViaMapStep = 2
                returnViaMapTime = now
                lastPigAttackTime = now
                offsetX = 0f
                offsetY = 0f
                noPigSince = 0L
                return true
            }

            2 -> {
                if (now - returnViaMapTime < 3000L) {
                    return true
                }
                returnViaMapStep = 0
                onStatusChanged("Procurando Porco...")
                return false
            }
        }
        return false
    }

    private fun findBrownPenCenterOnBigMap(frame: Bitmap): PointF? {
        val w = frame.width
        val h = frame.height

        val x0 = (w * 0.28f).toInt()
        val x1 = (w * 0.72f).toInt()
        val y0 = (h * 0.18f).toInt()
        val y1 = (h * 0.82f).toInt()

        val step = 12
        val halfWin = 36

        var bestScore = 0
        var bestX = 0f
        var bestY = 0f

        var y = y0 + halfWin
        while (y <= y1 - halfWin) {
            var x = x0 + halfWin
            while (x <= x1 - halfWin) {
                var hits = 0
                var wy = y - halfWin
                while (wy <= y + halfWin) {
                    var wx = x - halfWin
                    while (wx <= x + halfWin) {
                        if (isMapBrownPen(frame.getPixel(wx, wy))) {
                            hits++
                        }
                        wx += 12
                    }
                    wy += 12
                }
                if (hits > bestScore) {
                    bestScore = hits
                    bestX = x.toFloat()
                    bestY = y.toFloat()
                }
                x += step * 2
            }
            y += step * 2
        }

        return if (bestScore >= 22) PointF(bestX, bestY) else null
    }

    private fun isMapBrownPen(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 140..210 && g in 80..140 && b in 25..78 && (r - g) in 42..85 && (g - b) in 38..82
    }

    private fun checkAndDismissCaptcha(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        // Varre a região central procurando o botão amarelo/laranja "Não Estou Trapaceando"
        val sx0 = (w * 0.34f).toInt()
        val sx1 = (w * 0.66f).toInt()
        val sy0 = (h * 0.44f).toInt()
        val sy1 = (h * 0.64f).toInt()

        var sumX = 0L
        var sumY = 0L
        var minY = h
        var maxY = 0
        var minX = w
        var maxX = 0
        var yoCount = 0

        for (y in sy0 until sy1 step 6) {
            for (x in sx0 until sx1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                // Botão amarelo/laranja vivo do Kakele
                if (r > 185 && g in 85..245 && b < 78 && (r - b) > 125) {
                    sumX += x
                    sumY += y
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    yoCount++
                }
            }
        }

        // Precisa formar uma faixa retangular larga o suficiente (botão do Captcha)
        if (yoCount < 90 || (maxX - minX) < (w * 0.10f).toInt() || (maxY - minY) < (h * 0.025f).toInt()) {
            return false
        }

        val btnCx = (sumX / yoCount).toFloat()
        val btnCy = (sumY / yoCount).toFloat()

        // Confirma o fundo cinza-escuro da janela "Captcha" logo acima do botão
        val hdrY0 = (minY - (h * 0.095f).toInt()).coerceAtLeast(0)
        val hdrY1 = (minY - (h * 0.015f).toInt()).coerceAtLeast(hdrY0 + 2)
        val hdrX0 = minX.coerceIn(0, w - 1)
        val hdrX1 = maxX.coerceIn(hdrX0 + 2, w - 1)

        var hdrTotal = 0
        var hdrDarkGray = 0
        for (y in hdrY0 until hdrY1 step 6) {
            for (x in hdrX0 until hdrX1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                hdrTotal++
                if (r in 18..92 && g in 18..92 && b in 18..92 && abs(r - g) <= 18 && abs(g - b) <= 18) {
                    hdrDarkGray++
                }
            }
        }
        if (hdrTotal == 0 || (hdrDarkGray.toFloat() / hdrTotal) < 0.38f) return false

        if (now - lastCaptchaTapTime >= 1500L) {
            tapUiButton(now, btnCx, btnCy)
            lastCaptchaTapTime = now
            onStatusChanged("Captcha respondido!")
        }
        return true
    }

    private fun checkAndRenewHur(frame: Bitmap, now: Long): Boolean {
        val elapsed = now - lastHurCastTime
        if (lastHurCastTime > 0L && elapsed < hurDurationMs) {
            val remSec = ((hurDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitHurStatus("${remSec}s")
            return false
        }

        if (lastHurCastTime == 0L && isHurBuffVisible(frame)) {
            lastHurCastTime = now - 5000L
            emitHurStatus("Ativo")
            return false
        }

        if (now - lastAnySpellCastTime < spellGlobalCooldownMs) {
            emitHurStatus("CD...")
            return false
        }

        if (canTap(now)) {
            tapHurButton(frame, now)
            lastAnySpellCastTime = now
            emitHurStatus("24s")
            return true
        }
        return false
    }

    private fun checkAndRenewAtkS(frame: Bitmap, now: Long): Boolean {
        val elapsed = now - lastAtkSCastTime
        if (lastAtkSCastTime > 0L && elapsed < atkSDurationMs) {
            val remSec = ((atkSDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitAtkSStatus("${remSec}s")
            return false
        }

        if (now - lastAnySpellCastTime < spellGlobalCooldownMs) {
            emitAtkSStatus("CD...")
            return false
        }

        if (canTap(now)) {
            tapAtkSButton(frame, now)
            lastAnySpellCastTime = now
            emitAtkSStatus("24s")
            return true
        }
        return false
    }

    private fun isHurBuffVisible(frame: Bitmap): Boolean {
        val w = frame.width
        val h = frame.height
        val x0 = (w * 0.095f).toInt()
        val x1 = (w * 0.275f).toInt()
        val y0 = (h * 0.115f).toInt()
        val y1 = (h * 0.195f).toInt()
        var hits = 0
        for (y in y0 until y1 step 2) {
            for (x in x0 until x1 step 2) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r < 85 && g in 55..165 && b > 188 && (b - r) >= 115 && (b - g) >= 50) {
                    hits++
                    if (hits >= 30) return true
                }
            }
        }
        return false
    }

    private fun tapHurButton(frame: Bitmap, now: Long) {
        val pt = resolveButtonPosition(frame, "hurBtn", now, 0.595f, 0.892f)
        tapUiButton(now, pt.x, pt.y)
        lastHurCastTime = now
    }

    private fun tapAtkSButton(frame: Bitmap, now: Long) {
        val pt = resolveButtonPosition(frame, "atkSBtn", now, 0.644f, 0.892f)
        tapUiButton(now, pt.x, pt.y)
        lastAtkSCastTime = now
    }

    private fun pickAndLockNextPig(
        frame: Bitmap,
        allPigs: List<PigTarget>,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float,
        exclude: PigTarget? = null,
        statusPrefix: String = ""
    ): Boolean {
        val candidates = allPigs.filter { pig ->
            if (exclude != null && hypot((pig.x - exclude.x).toDouble(), (pig.y - exclude.y).toDouble()) < tileSize * 0.7f) {
                false
            } else {
                !isSpotBlacklisted(pig.x, pig.y, tileSize)
            }
        }
        if (candidates.isEmpty()) return false

        val best = candidates.firstOrNull { !it.behindFence } ?: candidates.first()

        if (!canTap(now)) return true

        tapMap(now, best.x, best.y, jitter = 3f)
        lastLockTapTime = now
        lastActionTime = now
        lastProgressTime = now
        bestApproachDist = best.dist
        lastLockedDist = best.dist
        hadLockedTarget = true
        lastPigAttackTime = now
        meleeSince = 0L
        noPigSince = 0L
        lastPatrolTapTime = 0L
        lastPatrolVecX = 0f; lastPatrolVecY = 0f

        val walkedRatio = ((best.dist - tileSize).coerceAtLeast(0f) / best.dist.coerceAtLeast(1f))
        chaseVecX = ((best.x - charX) * walkedRatio) / tileSize
        chaseVecY = ((best.y - charY) * walkedRatio) / tileSize

        onStatusChanged("${statusPrefix}Indo no Porco!")
        return true
    }

    private fun doPatrolStep(
        frame: Bitmap,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float
    ) {
        if (!canTap(now)) return
        currentState = State.PATROL

        val dest = findCleanPatrolTile(frame, charX, charY, tileSize)
        if (dest != null) {
            tapMap(now, dest.x, dest.y, jitter = 4f)
            lastActionTime = now
            lastPatrolTapTime = now
            onStatusChanged("Patrulhando (${dirLabel(patrolDirIdx)})...")
        } else {
            patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
            sameDirSteps = 0
            lastActionTime = now
            onStatusChanged("Procurando Porco...")
        }
    }

    /**
     * Verifica se o bonequinho de Perseguir (lado esquerdo, abaixo das barras HP/MP/XP)
     * está VERMELHO (ligado) em vez de AZUL/VERDE (desligado).
     */
    private fun isChaseModeActive(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height

        val cx = if (chaseButton.x > 0f) chaseButton.x.toInt() else (w * 0.075f).toInt()
        val cy = if (chaseButton.y > 0f) chaseButton.y.toInt() else (h * 0.330f).toInt()
        val rx = (w * 0.013f).toInt().coerceAtLeast(10)
        val ry = (h * 0.022f).toInt().coerceAtLeast(10)

        val minX = (cx - rx).coerceIn(0, w - 1)
        val maxX = (cx + rx).coerceIn(0, w - 1)
        val minY = (cy - ry).coerceIn(0, h - 1)
        val maxY = (cy + ry).coerceIn(0, h - 1)

        val step = ((rx * 2) / 16).coerceIn(1, 3)
        var redHits = 0
        var blueHits = 0
        var total = 0

        var y = minY
        while (y <= maxY) {
            var x = minX
            while (x <= maxX) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                total++
                if (r > 130 && g < 75 && b < 75 && (r - g) > 65 && (r - b) > 65) {
                    redHits++
                } else if (b > 115 && r < 95 && (b - r) > 35) {
                    blueHits++
                }
                x += step
            }
            y += step
        }

        val minRed = (total * 0.08f).toInt().coerceAtLeast(10)
        return redHits >= minRed && redHits > blueHits
    }

    private fun tapChaseButton(frame: Bitmap, now: Long) {
        // Não usa template matching aqui porque o ícone muda de cor (azul <-> vermelho)
        val tx = if (chaseButton.x > 0f) chaseButton.x else frame.width * 0.075f
        val ty = if (chaseButton.y > 0f) chaseButton.y else frame.height * 0.330f
        tapUiButton(now, tx, ty)
        lastChaseTapTime = now
    }

    private fun blacklistSpot(x: Float, y: Float, untilMs: Long) {
        ignoredSpots.add(IgnoredSpot(x, y, untilMs))
    }

    private fun isSpotBlacklisted(x: Float, y: Float, tileSize: Float): Boolean {
        val radius = tileSize * 0.9f
        return ignoredSpots.any { hypot((it.x - x).toDouble(), (it.y - y).toDouble()) < radius }
    }

    private fun registerKill() {
        offsetX += chaseVecX
        offsetY += chaseVecY
        chaseVecX = 0f
        chaseVecY = 0f
        noPigSince = 0L
    }

    private fun dirTowardHome(): Int {
        var best = patrolDirIdx
        var bestDot = -Float.MAX_VALUE
        for (i in patrolDirs.indices) {
            val (dx, dy) = patrolDirs[i]
            val dot = dx * (-offsetX) + dy * (-offsetY)
            if (dot > bestDot) {
                bestDot = dot
                best = i
            }
        }
        return best
    }

    private fun oppositeDir(idx: Int): Int = when (idx) {
        0 -> 2
        1 -> 3
        2 -> 0
        3 -> 1
        4 -> 7
        5 -> 6
        6 -> 5
        7 -> 4
        else -> -1
    }

    private fun nextNonOppositeDir(idx: Int): Int {
        return if (idx < 4) (idx + 1) % 4 else (idx + 1) % patrolDirs.size
    }

    private fun dirLabel(idx: Int): String = when (idx) {
        0 -> "Cima"
        1 -> "Esq"
        2 -> "Baixo"
        3 -> "Dir"
        else -> "Diag"
    }

    private fun captureFrameSignature(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val xs = floatArrayOf(0.30f, 0.38f, 0.62f, 0.70f, 0.80f)
        val ys = floatArrayOf(0.24f, 0.32f, 0.38f, 0.62f, 0.70f, 0.78f)
        val sig = IntArray(xs.size * ys.size)
        var i = 0
        for (yf in ys) {
            val py = (h * yf).toInt().coerceIn(0, h - 1)
            for (xf in xs) {
                val px = (w * xf).toInt().coerceIn(0, w - 1)
                sig[i++] = bitmap.getPixel(px, py)
            }
        }
        return sig
    }

    private fun hasCameraMoved(prev: IntArray, curr: IntArray): Boolean {
        if (prev.size != curr.size) return true
        var changed = 0
        var valid = 0
        for (i in prev.indices) {
            val p1 = prev[i]
            val p2 = curr[i]
            // Ignora pontos sobre água animada (ondas mudam pixel mesmo parado)
            if (isWater(p1) && isWater(p2)) continue
            valid++
            val diff = abs(Color.red(p1) - Color.red(p2)) +
                abs(Color.green(p1) - Color.green(p2)) +
                abs(Color.blue(p1) - Color.blue(p2))
            if (diff > 36) changed++
        }
        val needed = (valid / 3).coerceAtLeast(6)
        return changed >= needed
    }

    private fun isCharOnBrownGround(bitmap: Bitmap, charX: Float, charY: Float, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val d = (tileSize * 0.72f).toInt()
        val offsets = arrayOf(
            intArrayOf(-d, 0), intArrayOf(d, 0),
            intArrayOf(0, -d), intArrayOf(0, d),
            intArrayOf(-d, -d), intArrayOf(d, -d),
            intArrayOf(-d, d), intArrayOf(d, d)
        )
        var brown = 0
        var green = 0
        for (o in offsets) {
            val px = (charX.toInt() + o[0]).coerceIn(0, w - 1)
            val py = (charY.toInt() + o[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isBrownGround(p)) brown++
            else if (isGreenGrass(p)) green++
        }
        return brown >= 3 && brown >= green
    }

    private fun hasFenceBetween(
        bitmap: Bitmap,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        tileSize: Float
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < tileSize * 1.15f) return false

        val startDist = tileSize * 0.75f
        val endDist = dist - tileSize * 0.60f
        if (endDist <= startDist) return false

        val perpX = -dy / dist
        val perpY = dx / dist
        val laneOffsets = floatArrayOf(-16f, 0f, 16f)

        val steps = ((endDist - startDist) / 8f).toInt().coerceAtLeast(4)
        var fenceHits = 0
        for (i in 0..steps) {
            val d = startDist + (endDist - startDist) * (i.toFloat() / steps)
            val bx = x1 + (dx / dist) * d
            val by = y1 + (dy / dist) * d
            for (off in laneOffsets) {
                val sx = (bx + perpX * off).toInt().coerceIn(0, w - 1)
                val sy = (by + perpY * off).toInt().coerceIn(0, h - 1)
                if (isWoodenFence(bitmap.getPixel(sx, sy))) {
                    fenceHits++
                    if (fenceHits >= 6) return true
                }
            }
        }
        return false
    }

    private fun isInsideUiExclusion(x: Float, y: Float, w: Int, h: Int): Boolean {
        if (hudRight > hudLeft && hudBottom > hudTop) {
            if (x in hudLeft..hudRight && y in hudTop..hudBottom) return true
        }
        if (x < w * 0.28f && y < h * 0.20f) return true
        if (x < w * 0.11f && y < h * 0.44f) return true
        if (x < w * 0.24f && y > h * 0.62f) return true
        if (x > w * 0.88f && y < h * 0.25f) return true
        if (x > w * 0.78f && y > h * 0.56f) return true
        if (y > h * 0.80f && x > w * 0.45f && x < w * 0.76f) return true
        return false
    }

    private fun findCleanPatrolTile(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        val tooFar = hypot(offsetX.toDouble(), offsetY.toDouble()) > leashTiles
        if (tooFar) {
            patrolDirIdx = dirTowardHome()
            sameDirSteps = 0
        } else if (sameDirSteps >= 4) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
        }

        val forbiddenRev = if (tooFar) -1 else oppositeDir(lastMovedDirIdx)
        val onBrown = isCharOnBrownGround(bitmap, charX, charY, tileSize)
        val brownPreferences = if (onBrown) booleanArrayOf(true, false) else booleanArrayOf(false)

        for (preferBrown in brownPreferences) {
            for (allowReverse in booleanArrayOf(false, true)) {
                for (attempt in patrolDirs.indices) {
                    val idx = (patrolDirIdx + attempt) % patrolDirs.size
                    if (!allowReverse && idx == forbiddenRev) continue

                    val (dx, dy) = patrolDirs[idx]
                    for (scale in floatArrayOf(1.0f, 0.78f, 0.60f)) {
                        val tx = (charX + dx * scale * tileSize).coerceIn(bitmap.width * 0.12f, bitmap.width * 0.86f)
                        val ty = (charY + dy * scale * tileSize).coerceIn(bitmap.height * 0.10f, bitmap.height * 0.82f)
                        if (isInsideUiExclusion(tx, ty, bitmap.width, bitmap.height)) continue

                        if (!isCleanWalkableTile(bitmap, tx.toInt(), ty.toInt(), preferBrown)) continue
                        if (hasFenceBetween(bitmap, charX, charY, tx, ty, tileSize)) continue

                        if (idx == patrolDirIdx) {
                            sameDirSteps++
                        } else {
                            patrolDirIdx = idx
                            sameDirSteps = 1
                        }
                        lastMovedDirIdx = idx
                        lastPatrolVecX = (tx - charX) / tileSize
                        lastPatrolVecY = (ty - charY) / tileSize
                        offsetX += lastPatrolVecX
                        offsetY += lastPatrolVecY
                        return PointF(tx, ty)
                    }
                }
            }
        }
        return null
    }

    private fun findAllPigs(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): List<PigTarget> {
        val w = bitmap.width
        val h = bitmap.height

        val startX = (w * 0.08f).toInt()
        val endX = (w * 0.90f).toInt()
        val startY = (h * 0.04f).toInt()
        val endY = (h * 0.86f).toInt()

        val found = mutableListOf<PigTarget>()
        val minClusterDist = tileSize * 0.65f
        val step = 5

        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                if (isInsideUiExclusion(x.toFloat(), y.toFloat(), w, h)) continue

                val pixel = bitmap.getPixel(x, y)
                if (!isPigPink(pixel)) continue
                if (!isPigPink(bitmap.getPixel((x + 4).coerceAtMost(w - 1), y))) continue

                if (found.any { abs(it.x - x) < minClusterDist && abs(it.y - y) < minClusterDist }) {
                    continue
                }

                var sumX = 0f
                var sumY = 0f
                var count = 0
                val boxR = (tileSize * 0.42f).toInt()
                val minX = (x - boxR).coerceAtLeast(0)
                val maxX = (x + boxR).coerceAtMost(w - 1)
                val minY = (y - boxR).coerceAtLeast(0)
                val maxY = (y + boxR).coerceAtMost(h - 1)

                for (py in minY..maxY step 4) {
                    for (px in minX..maxX step 4) {
                        if (isPigPink(bitmap.getPixel(px, py))) {
                            sumX += px
                            sumY += py
                            count++
                        }
                    }
                }

                if (count < 6) continue

                val cx = sumX / count
                val cy = (sumY / count + tileSize * 0.08f).coerceAtMost(h - 1f)

                val dist = hypot((cx - charX).toDouble(), (cy - charY).toDouble()).toFloat()
                if (dist < tileSize * 0.45f) continue

                if (!hasValidGroundAround(bitmap, cx.toInt(), cy.toInt(), tileSize)) continue

                val locked = hasTrueRedTargetBox(bitmap, cx.toInt(), cy.toInt(), tileSize)
                val behindFence = hasFenceBetween(bitmap, charX, charY, cx, cy, tileSize)
                found.add(PigTarget(cx, cy, dist, locked, behindFence))
            }
        }

        found.sortBy { it.dist }
        return found
    }

    private fun hasValidGroundAround(bitmap: Bitmap, x: Int, y: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val d = (tileSize * 0.44f).toInt()
        val offsets = arrayOf(
            intArrayOf(0, d), intArrayOf(0, -d),
            intArrayOf(-d, 0), intArrayOf(d, 0),
            intArrayOf(-d, d), intArrayOf(d, d)
        )
        var hits = 0
        for (o in offsets) {
            val px = (x + o[0]).coerceIn(0, w - 1)
            val py = (y + o[1]).coerceIn(0, h - 1)
            if (isValidGround(bitmap.getPixel(px, py))) {
                hits++
                if (hits >= 1) return true
            }
        }
        return false
    }

    private fun hasTrueRedTargetBox(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val minR = (tileSize * 0.38f).toInt()
        val maxR = (tileSize * 0.56f).toInt()
        var sidesHit = 0

        if (hasContinuousRedEdge(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, verticalEdge = true)) {
            sidesHit++
        }
        if (hasContinuousRedEdge(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, verticalEdge = true)) {
            sidesHit++
        }
        if (hasContinuousRedEdge(bitmap, (cy + minR).coerceAtMost(h - 1), (cy + maxR).coerceAtMost(h - 1), cx, verticalEdge = false)) {
            sidesHit++
        }

        return sidesHit >= 2
    }

    private fun hasContinuousRedEdge(
        bitmap: Bitmap,
        start: Int,
        end: Int,
        centerAlong: Int,
        verticalEdge: Boolean
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        for (coord in start..end step 2) {
            var redCount = 0
            for (d in -24..24 step 4) {
                val px = if (verticalEdge) coord else (centerAlong + d).coerceIn(0, w - 1)
                val py = if (verticalEdge) (centerAlong + d).coerceIn(0, h - 1) else coord
                if (isTargetRed(bitmap.getPixel(px, py))) redCount++
            }
            if (redCount >= 8) return true
        }
        return false
    }

    private fun isTargetRed(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 205 && g < 50 && b < 50
    }

    private fun isPigPink(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 195 && g in 95..185 && b in 115..200 && r > b + 8 && (r - g) > 35 && (b - g) > 8
    }

    private fun isBrownGround(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 130..255 && g in 70..215 && b in 12..145 && (r - g) in 38..85 && (g - b) >= 42
    }

    private fun isGreenGrass(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g in 110..225 && (g - r) >= 42 && (g - b) >= 60
    }

    private fun isWoodenFence(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 115..195 && g in 36..72 && b <= 22 && (r - g) >= 75
    }

    private fun isRedCaveFloor(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Piso vermelho/bordô de cavernas do Kakele (~RGB 80..135, 16..55, 16..55)
        return r in 76..145 && g in 14..58 && b in 14..58 && (r - g) >= 42 && abs(g - b) <= 18
    }

    private fun isStoneFloor(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Piso de pedra cinza/bege de cidades, templos e masmorras
        return r in 85..185 && g in 85..185 && b in 85..185 && abs(r - g) <= 22 && abs(g - b) <= 22
    }

    private fun isCaveWall(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Parede marrom-escura de caverna (~RGB 50, 24, 3) ou preto sólido
        return r <= 76 && g <= 46 && b <= 18
    }

    private fun isRedRoofOrWall(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        // Apenas telhados vermelho-vivo externos (não confunde com piso bordô de caverna!)
        return r >= 158 && g <= 52 && b <= 52 && (r - g) >= 105
    }

    private fun isTreeShadowOrDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r < 55 && g < 102 && b < 45
    }

    private fun isWater(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b > 140 && b > r + 40 && b > g + 15
    }

    private fun isValidGround(pixel: Int): Boolean =
        isBrownGround(pixel) || isGreenGrass(pixel) || isRedCaveFloor(pixel) || isStoneFloor(pixel)

    private fun isCleanWalkableTile(
        bitmap: Bitmap,
        x: Int,
        y: Int,
        preferBrown: Boolean = false
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val checks = arrayOf(
            intArrayOf(0, 0),
            intArrayOf(-14, 0),
            intArrayOf(14, 0),
            intArrayOf(0, -14),
            intArrayOf(0, 14),
            intArrayOf(-24, -24),
            intArrayOf(24, -24),
            intArrayOf(-24, 24),
            intArrayOf(24, 24)
        )
        var validCount = 0
        var brownCount = 0
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isWoodenFence(p) || isCaveWall(p) || isRedRoofOrWall(p) || isPigPink(p) || isWater(p) || isTargetRed(p) || isTreeShadowOrDark(p)) {
                return false
            }
            if (isValidGround(p)) validCount++
            if (isBrownGround(p)) brownCount++
        }
        return if (preferBrown) brownCount >= 6 else validCount >= 5
    }
}
