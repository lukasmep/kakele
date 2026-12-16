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
    private val onAtkSStatusChanged: (status: String) -> Unit = {}
) {

    enum class State { IDLE, HUNTING, PATROL }

    private data class PigTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean,
        val behindFence: Boolean
    )

    private data class IgnoredSpot(
        val x: Float,
        val y: Float,
        val untilMs: Long
    )

    var isRunning = false
    private var pausedFlag = false
    val isPaused: Boolean
        get() = pausedFlag
    var isAutoHurEnabled = false
    var isAutoAtkSEnabled = false
    var currentState = State.IDLE

    var killGoal = 10
    var currentKills = 0

    // Pontos calibrados (salvos permanentemente no BotService via SharedPreferences)
    var patrolPointA = PointF(0f, 0f)
    var patrolPointB = PointF(0f, 0f)
    var attackButton = PointF(0f, 0f)
    var chaseButton = PointF(0f, 0f)
    var hurButton = PointF(0f, 0f)
    var atkSButton = PointF(0f, 0f)

    private var goingToB = true
    private var lastTapTime = 0L
    private var lastLockTapTime = 0L
    private var lastChaseTapTime = 0L
    private var lastPatrolTapTime = 0L
    private var lastActionTime = 0L
    private var lastCaptchaTapTime = 0L

    // Controle do Auto-Hur (espera até faltar ~1s para renovar, nunca spamma)
    private var lastHurCastTime = 0L
    private var lastHurUiText = ""
    private val hurDurationMs = 24000L // ~25s de duração -> renova faltando ~1s

    // Controle do Auto-AtkS (mesma lógica segura sem spam)
    private var lastAtkSCastTime = 0L
    private var lastAtkSUiText = ""
    private val atkSDurationMs = 24000L

    // Cooldown global entre magias (evita "Você está exausto." ao ativar Hur + AtkS juntos)
    private var lastAnySpellCastTime = 0L
    private val spellGlobalCooldownMs = 2300L

    // Retorno automático ao chiqueirinho pelo minimapa após 30s sem atacar porco
    private var lastPigAttackTime = 0L
    private val noPigReturnTimeoutMs = 30000L
    private var returnViaMapStep = 0 // 0=normal, 1=mapa aberto aguardando clique, 2=caminhando de volta
    private var returnViaMapTime = 0L

    private var hadLockedTarget = false
    private var lastLockedDist = Float.MAX_VALUE
    private var bestApproachDist = Float.MAX_VALUE
    private var lastProgressTime = 0L
    private var meleeSince = 0L
    private var noPigSince = 0L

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
        returnViaMapStep = 0
        prevFrameSig = null
        ignoredSpots.clear()
        onStatusChanged("Parado")
    }

    fun setPaused(paused: Boolean) {
        pausedFlag = paused
        if (paused) {
            onStatusChanged("Pausado")
        } else if (isRunning) {
            val now = System.currentTimeMillis()
            lastProgressTime = now
            lastPigAttackTime = now
            returnViaMapStep = 0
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
        if (!isRunning && !isAutoHurEnabled && !isAutoAtkSEnabled) return
        val now = System.currentTimeMillis()

        // -1) Prioridade máxima: detectar e clicar no Captcha ("Não Estou Trapaceando")
        if (checkAndDismissCaptcha(frame, now)) return

        // 0) Magias automáticas (Hur e AtkS) com trava de tempo real para nunca spammar
        if (isAutoHurEnabled) {
            if (checkAndRenewHur(frame, now)) return
        }
        if (isAutoAtkSEnabled) {
            if (checkAndRenewAtkS(frame, now)) return
        }

        if (!isRunning) return

        // 0.5) Se passou de 30s sem atacar nenhum porco, abre o minimapa e clica no meio do chiqueirinho
        if (handleReturnToPenViaMinimap(frame, now)) return

        val tileSize = frame.height * 0.0914f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        ignoredSpots.removeAll { it.untilMs <= now }

        val currSig = captureFrameSignature(frame)
        val cameraMoved = prevFrameSig?.let { hasCameraMoved(it, currSig) } ?: true
        prevFrameSig = currSig

        if (lastPatrolTapTime > 0L && now - lastPatrolTapTime in 700L..2200L && !cameraMoved) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
            lastPatrolTapTime = 0L
            offsetX -= lastPatrolVecX; offsetY -= lastPatrolVecY
            lastPatrolVecX = 0f; lastPatrolVecY = 0f
        }

        val chaseOn = isChaseModeActive(frame)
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
        if (hadLockedTarget && lastLockedDist <= tileSize * 3.0f) {
            hadLockedTarget = false
            lastLockedDist = Float.MAX_VALUE
            meleeSince = 0L
            registerKill()
            currentKills++
            onKillCountUpdated(currentKills, killGoal)
            justKilled = true

            if (currentKills >= killGoal) {
                stop()
                onGoalReached()
                return
            }
        } else {
            hadLockedTarget = false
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

        // 5) Nenhum Porco disponível na tela: patrulha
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
     * Se ficar mais de 30s sem atacar nenhum porco, abre o minimapa (canto superior direito)
     * e clica exatamente no meio do retângulo marrom do chiqueirinho no mapa grande.
     */
    private fun handleReturnToPenViaMinimap(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        when (returnViaMapStep) {
            0 -> {
                if (lastPigAttackTime > 0L && now - lastPigAttackTime >= noPigReturnTimeoutMs) {
                    if (!canTap(now)) return true
                    // Passo 1: clica no minimapa (canto superior direito)
                    tapUiButton(now, w * 0.955f, h * 0.145f)
                    returnViaMapStep = 1
                    returnViaMapTime = now
                    hadLockedTarget = false
                    onStatusChanged("30s sem porco: abrindo mapa...")
                    return true
                }
                return false
            }

            1 -> {
                // Aguarda ~900ms para o mapa grande abrir completamente
                if (now - returnViaMapTime < 900L) return true
                if (!canTap(now)) return true

                val penCenter = findBrownPenCenterOnBigMap(frame)
                if (penCenter != null) {
                    tapUiButton(now, penCenter.x, penCenter.y)
                    onStatusChanged("Voltando ao chiqueirinho...")
                } else {
                    // Fallback: fecha o mapa clicando no canto superior direito novamente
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
                // Aguarda ~3s enquanto o personagem caminha de volta pelo pathfinding do jogo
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

    /**
     * Procura o retângulo marrom do chiqueirinho no mapa grande aberto (RGB médio ~177, 111, 48)
     * usando uma janela deslizante para achar exatamente o centro do cercado.
     */
    private fun findBrownPenCenterOnBigMap(frame: Bitmap): PointF? {
        val w = frame.width
        val h = frame.height

        // Área interna do mapa grande (ignora bordas e HUD)
        val x0 = (w * 0.28f).toInt()
        val x1 = (w * 0.72f).toInt()
        val y0 = (h * 0.18f).toInt()
        val y1 = (h * 0.82f).toInt()

        val step = 12
        val halfWin = 36 // janela 72x72px (~tamanho central do chiqueirinho no mapa grande)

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

        // Exige pelo menos 22 pontos marrons dentro da janela 7x7 (49 pontos) para confirmar que é o chiqueirinho
        return if (bestScore >= 22) PointF(bestX, bestY) else null
    }

    private fun isMapBrownPen(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 140..210 && g in 80..140 && b in 25..78 && (r - g) in 42..85 && (g - b) in 38..82
    }

    /**
     * Detecta o popup central "Captcha" com o botão amarelo/laranja "Não Estou Trapaceando"
     * e clica automaticamente no centro do botão.
     */
    private fun checkAndDismissCaptcha(frame: Bitmap, now: Long): Boolean {
        val w = frame.width
        val h = frame.height

        // 1) Verifica o fundo cinza-escuro do cabeçalho "Captcha" (x: 40%..60%, y: 41%..47%)
        val hx0 = (w * 0.40f).toInt()
        val hx1 = (w * 0.60f).toInt()
        val hy0 = (h * 0.41f).toInt()
        val hy1 = (h * 0.47f).toInt()

        var hdrTotal = 0
        var hdrDarkGray = 0
        for (y in hy0 until hy1 step 6) {
            for (x in hx0 until hx1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                hdrTotal++
                if (r in 20..85 && g in 20..85 && b in 20..85 && abs(r - g) <= 16 && abs(g - b) <= 16) {
                    hdrDarkGray++
                }
            }
        }
        if (hdrTotal == 0 || (hdrDarkGray.toFloat() / hdrTotal) < 0.50f) return false

        // 2) Verifica o botão amarelo/laranja "Não Estou Trapaceando" (x: 40%..60%, y: 50%..56%)
        val bx0 = (w * 0.40f).toInt()
        val bx1 = (w * 0.60f).toInt()
        val by0 = (h * 0.50f).toInt()
        val by1 = (h * 0.56f).toInt()

        var btnTotal = 0
        var btnYellowOrange = 0
        for (y in by0 until by1 step 6) {
            for (x in bx0 until bx1 step 8) {
                val p = frame.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                btnTotal++
                // Botão pulsa entre amarelo vivo e laranja
                if (r > 195 && g in 95..245 && b < 68) {
                    btnYellowOrange++
                }
            }
        }
        if (btnTotal == 0 || (btnYellowOrange.toFloat() / btnTotal) < 0.45f) return false

        // Captcha confirmado na tela! Clica no centro do botão com cooldown de 1,5s
        if (now - lastCaptchaTapTime >= 1500L) {
            tapUiButton(now, w * 0.50f, h * 0.53f)
            lastCaptchaTapTime = now
            onStatusChanged("Captcha respondido!")
        }
        return true
    }

    /**
     * Renova o Hur respeitando o tempo real da magia (~25s):
     * Nunca solta novamente antes de passar 24s (faltando ~1 segundo).
     */
    private fun checkAndRenewHur(frame: Bitmap, now: Long): Boolean {
        val elapsed = now - lastHurCastTime
        if (lastHurCastTime > 0L && elapsed < hurDurationMs) {
            val remSec = ((hurDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitHurStatus("${remSec}s")
            return false
        }

        // Se ainda não deu o primeiro cast, checa se o buff já está ativo no canto superior esquerdo
        if (lastHurCastTime == 0L && isHurBuffVisible(frame)) {
            lastHurCastTime = now - 5000L
            emitHurStatus("Ativo")
            return false
        }

        // Espera o cooldown global da outra magia (evita "Você está exausto.")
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

    /**
     * Renova o AtkS (botão ao lado do Hur) aguardando o CD global do Hur para não dar "Você está exausto.".
     */
    private fun checkAndRenewAtkS(frame: Bitmap, now: Long): Boolean {
        val elapsed = now - lastAtkSCastTime
        if (lastAtkSCastTime > 0L && elapsed < atkSDurationMs) {
            val remSec = ((atkSDurationMs - elapsed + 999L) / 1000L).coerceAtLeast(1L)
            emitAtkSStatus("${remSec}s")
            return false
        }

        // Espera o cooldown global da outra magia (evita "Você está exausto.")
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
        val tx = if (hurButton.x > 0f) hurButton.x else frame.width * 0.595f
        val ty = if (hurButton.y > 0f) hurButton.y else frame.height * 0.892f
        tapUiButton(now, tx, ty)
        lastHurCastTime = now
    }

    private fun tapAtkSButton(frame: Bitmap, now: Long) {
        // Padrão pré-calibrado no segundo botão verde ao lado do Hur (0.644w, 0.892h)
        val tx = if (atkSButton.x > 0f) atkSButton.x else frame.width * 0.644f
        val ty = if (atkSButton.y > 0f) atkSButton.y else frame.height * 0.892f
        tapUiButton(now, tx, ty)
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

        if (patrolPointA.x > 0f && patrolPointA.y > 0f && patrolPointB.x > 0f && patrolPointB.y > 0f) {
            val dest = if (goingToB) patrolPointB else patrolPointA
            tapMap(now, dest.x, dest.y, jitter = 5f)
            goingToB = !goingToB
            lastActionTime = now
            lastPatrolTapTime = now
            onStatusChanged(if (goingToB) "Indo ao Ponto A..." else "Indo ao Ponto B...")
            return
        }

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

    private fun isChaseModeActive(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height

        val cx = if (chaseButton.x > 0f) chaseButton.x.toInt() else (w * 0.912f).toInt()
        val cy = if (chaseButton.y > 0f) chaseButton.y.toInt() else (h * 0.941f).toInt()
        val rx = (w * 0.032f).toInt().coerceAtLeast(28)
        val ry = (h * 0.055f).toInt().coerceAtLeast(28)

        val minX = (cx - rx).coerceIn(0, w - 1)
        val maxX = (cx + rx).coerceIn(0, w - 1)
        val minY = (cy - ry).coerceIn(0, h - 1)
        val maxY = (cy + ry).coerceIn(0, h - 1)

        var redHits = 0
        for (y in minY..maxY step 3) {
            for (x in minX..maxX step 3) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r > 105 && g < 55 && b < 55 && (r - g) > 65 && (r - b) > 65) {
                    redHits++
                    if (redHits >= 18) return true
                }
            }
        }
        return false
    }

    private fun tapChaseButton(frame: Bitmap, now: Long) {
        val tx = if (chaseButton.x > 0f) chaseButton.x else frame.width * 0.912f
        val ty = if (chaseButton.y > 0f) chaseButton.y else frame.height * 0.941f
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
        for (i in prev.indices) {
            val p1 = prev[i]
            val p2 = curr[i]
            val diff = abs(Color.red(p1) - Color.red(p2)) +
                abs(Color.green(p1) - Color.green(p2)) +
                abs(Color.blue(p1) - Color.blue(p2))
            if (diff > 32) changed++
        }
        return changed >= 3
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
        if (x < w * 0.28f && y < h * 0.20f) return true
        if (x < w * 0.11f && y < h * 0.44f) return true
        if (x < w * 0.24f && y > h * 0.62f) return true
        if (x > w * 0.88f && y < h * 0.25f) return true
        if (x > w * 0.78f && y > h * 0.56f) return true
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
        return r > 195 && g in 90..190 && b in 120..245 && (r - g) > 35 && (b - g) > 10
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

    private fun isTreeShadowOrDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r < 60 && g < 108 && b < 55
    }

    private fun isWater(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b > 140 && b > r + 40 && b > g + 15
    }

    private fun isValidGround(pixel: Int): Boolean = isBrownGround(pixel) || isGreenGrass(pixel)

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
            if (isWoodenFence(p) || isPigPink(p) || isWater(p) || isTargetRed(p) || isTreeShadowOrDark(p)) {
                return false
            }
            if (isValidGround(p)) validCount++
            if (isBrownGround(p)) brownCount++
        }
        return if (preferBrown) brownCount >= 6 else validCount >= 6
    }
}
