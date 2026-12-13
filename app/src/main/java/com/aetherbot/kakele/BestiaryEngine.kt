package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.random.Random

class BestiaryEngine(
    private val onTap: (x: Float, y: Float) -> Unit,
    private val onKillCountUpdated: (current: Int, goal: Int) -> Unit,
    private val onGoalReached: () -> Unit,
    private val onStatusChanged: (status: String) -> Unit
) {

    enum class State { IDLE, SCAN_TARGET, APPROACH, WAIT_KILL, PATROL }

    private data class PigTarget(
        val x: Float,
        val y: Float,
        val dist: Float,
        val isLocked: Boolean,
        val behindFence: Boolean
    )

    var isRunning = false
    var currentState = State.IDLE

    var killGoal = 10
    var currentKills = 0

    // Pontos opcionais calibrados no HUD
    var patrolPointA = PointF(0f, 0f)
    var patrolPointB = PointF(0f, 0f)
    var attackButton = PointF(0f, 0f)

    private var goingToB = true
    private var lastActionTime = 0L
    private var lastTapTime = 0L
    private var lastWalkTapTime = 0L
    private var approachStart = 0L

    private var hadLockedTarget = false
    private var lastLockedDist = Float.MAX_VALUE
    private var noMoveFrames = 0
    private var ignorePigsUntil = 0L

    // --- Melhorias: acompanhar porco que anda e não largar o local ---
    private var bestApproachDist = Float.MAX_VALUE
    private var lastProgressTime = 0L
    private var noPigSince = 0L
    private val noPigPatrolDelayMs = 2500L   // espera antes de sair patrulhando quando não vê porco

    // Deslocamento estimado desde que o bot iniciou (em tiles) + "coleira"
    private var offsetX = 0f
    private var offsetY = 0f
    private var chaseVecX = 0f
    private var chaseVecY = 0f
    private var lastPatrolVecX = 0f
    private var lastPatrolVecY = 0f
    var leashTiles = 5f   // distância máxima que a patrulha pode se afastar do ponto inicial

    // Passos mais curtos (2.2 tiles) para patrulhar sem escapar pelo portão do cercado
    private val patrolDirs = arrayOf(
        Pair(0f, -2.2f),   // 0: Cima
        Pair(-2.2f, 0f),   // 1: Esquerda
        Pair(0f, 2.2f),    // 2: Baixo
        Pair(2.2f, 0f),    // 3: Direita
        Pair(-1.8f, -1.8f),// 4: Cima-Esquerda
        Pair(1.8f, -1.8f), // 5: Cima-Direita
        Pair(-1.8f, 1.8f), // 6: Baixo-Esquerda
        Pair(1.8f, 1.8f)   // 7: Baixo-Direita
    )
    private var patrolDirIdx = 0
    private var lastMovedDirIdx = -1
    private var sameDirSteps = 0
    private var lastPatrolTapTime = 0L
    private var prevFrameSig: IntArray? = null

    private val tapGapMs = 300L

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.SCAN_TARGET
        lastActionTime = System.currentTimeMillis()
        lastTapTime = 0L
        lastWalkTapTime = 0L
        lastPatrolTapTime = 0L
        approachStart = 0L
        hadLockedTarget = false
        lastLockedDist = Float.MAX_VALUE
        noMoveFrames = 0
        ignorePigsUntil = 0L
        patrolDirIdx = 0
        lastMovedDirIdx = -1
        sameDirSteps = 0
        prevFrameSig = null
        bestApproachDist = Float.MAX_VALUE
        lastProgressTime = 0L
        noPigSince = 0L
        offsetX = 0f; offsetY = 0f
        chaseVecX = 0f; chaseVecY = 0f
        lastPatrolVecX = 0f; lastPatrolVecY = 0f
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        currentState = State.IDLE
        hadLockedTarget = false
        prevFrameSig = null
        onStatusChanged("Parado")
    }

    private fun canTap(now: Long): Boolean = (now - lastTapTime) >= tapGapMs

    private fun tap(now: Long, x: Float, y: Float, jitter: Float = 3f) {
        tapWithJitter(x, y, jitter)
        lastTapTime = now
    }

    fun processFrame(frame: Bitmap) {
        if (!isRunning) return
        val now = System.currentTimeMillis()

        // Medição exata da grade do Kakele: 1 tile = 9,14% da altura da tela, personagem em (50%, 50%)
        val tileSize = frame.height * 0.0914f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        val currSig = captureFrameSignature(frame)
        val cameraMoved = prevFrameSig?.let { hasCameraMoved(it, currSig) } ?: true
        prevFrameSig = currSig

        // Se patrulhou e a câmera não mexeu, muda de direção (sem inverter 180° imediatamente)
        if (lastPatrolTapTime > 0L && now - lastPatrolTapTime in 900L..2600L && !cameraMoved) {
            patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
            sameDirSteps = 0
            lastPatrolTapTime = 0L
            offsetX -= lastPatrolVecX; offsetY -= lastPatrolVecY
            lastPatrolVecX = 0f; lastPatrolVecY = 0f
        }

        val allPigs = findAllPigs(frame, charX, charY, tileSize)
        val reachablePigs = allPigs.filter { !it.behindFence }

        val lockedPig = allPigs.firstOrNull { it.isLocked }
        val lockedReachable = reachablePigs.firstOrNull { it.isLocked }

        // 1. Confirmação instantânea de abate quando a mira vermelha some de perto
        if (hadLockedTarget && lockedPig == null && lastLockedDist <= tileSize * 2.2f) {
            hadLockedTarget = false
            lastLockedDist = Float.MAX_VALUE
            noMoveFrames = 0
            registerKill()
            currentKills++
            onKillCountUpdated(currentKills, killGoal)

            if (currentKills >= killGoal) {
                stop()
                onGoalReached()
                return
            }

            lastActionTime = now
            currentState = State.SCAN_TARGET
            onStatusChanged("Abate ($currentKills/$killGoal) - Próximo!")
            engageBestPig(frame, reachablePigs, now, charX, charY, tileSize)
            return
        }

        when (currentState) {
            State.SCAN_TARGET -> {
                engageBestPig(frame, reachablePigs, now, charX, charY, tileSize)
            }

            State.APPROACH -> {
                val activePig = lockedReachable ?: reachablePigs.firstOrNull()
                if (activePig == null) {
                    hadLockedTarget = false
                    noMoveFrames = 0
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Sem porco acessível, patrulhando...")
                    return
                }

                hadLockedTarget = activePig.isLocked
                lastLockedDist = activePig.dist

                // Chegou a 1 quadrado (lateral ou diagonal): entra em combate
                if (activePig.dist <= tileSize * 1.48f) {
                    if (!activePig.isLocked && canTap(now)) {
                        tap(now, activePig.x, activePig.y)
                        hadLockedTarget = true
                    } else if (attackButton.x > 0f && attackButton.y > 0f && canTap(now)) {
                        tap(now, attackButton.x, attackButton.y)
                    }
                    noMoveFrames = 0
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                    return
                }

                // Progresso = a câmera andou OU o porco ficou mais perto.
                // Timeout de 3,2s (~3 frames de captura) evita desistir cedo quando o porco dá 1 passo.
                if (cameraMoved || activePig.dist < bestApproachDist - tileSize * 0.25f) {
                    lastProgressTime = now
                }
                if (activePig.dist < bestApproachDist) bestApproachDist = activePig.dist

                if (now - lastProgressTime > 3200L || now - approachStart > 10000L) {
                    noMoveFrames = 0
                    hadLockedTarget = false
                    ignorePigsUntil = now + 1800L
                    patrolDirIdx = nextNonOppositeDir(patrolDirIdx)
                    sameDirSteps = 0
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Contornando obstáculo...")
                    return
                }

                // Se perdeu a mira vermelha, trava de novo e já caminha na sequência
                if (!activePig.isLocked && canTap(now)) {
                    tap(now, activePig.x, activePig.y)
                    hadLockedTarget = true
                    val walk = findBestAdjacentWalkTile(frame, activePig, charX, charY, tileSize)
                    if (walk != null) {
                        tapWithJitter(walk.x, walk.y, jitter = 3f)
                        lastWalkTapTime = now
                    }
                    onStatusChanged("Indo até Porco...")
                    return
                }

                // Re-mira o destino com frequência: perto do porco a cada 0,45 s, longe a cada 0,8 s
                val retapMs = if (activePig.dist <= tileSize * 3.2f) 450L else 800L
                if (canTap(now) && now - lastWalkTapTime >= retapMs) {
                    val walk = findBestAdjacentWalkTile(frame, activePig, charX, charY, tileSize)
                    if (walk != null) {
                        tap(now, walk.x, walk.y, jitter = 3f)
                        lastWalkTapTime = now
                        onStatusChanged("Andando até Porco...")
                    } else {
                        noMoveFrames = 0
                        hadLockedTarget = false
                        ignorePigsUntil = now + 1600L
                        currentState = State.PATROL
                        onStatusChanged("Sem acesso ao Porco, patrulhando...")
                    }
                }
            }

            State.WAIT_KILL -> {
                if (lockedPig != null && !lockedPig.behindFence) {
                    hadLockedTarget = true
                    lastLockedDist = lockedPig.dist

                    if (lockedPig.dist > tileSize * 1.55f) {
                        approachStart = now
                        lastProgressTime = now
                        bestApproachDist = Float.MAX_VALUE
                        noMoveFrames = 0
                        currentState = State.APPROACH
                        val walk = findBestAdjacentWalkTile(frame, lockedPig, charX, charY, tileSize)
                        if (walk != null && canTap(now)) {
                            tap(now, walk.x, walk.y, jitter = 3f)
                            lastWalkTapTime = now
                        }
                        onStatusChanged("Perseguindo Porco...")
                        return
                    }

                    if (now - lastActionTime > 3800L) {
                        hadLockedTarget = false
                        currentState = State.SCAN_TARGET
                        lastActionTime = now
                    }
                    return
                }

                if (now - lastActionTime < 800L) return

                val adjacentPig = reachablePigs.firstOrNull { it.dist <= tileSize * 1.48f }
                if (adjacentPig != null && now - lastActionTime < 2200L) {
                    if (canTap(now)) {
                        tap(now, adjacentPig.x, adjacentPig.y)
                        hadLockedTarget = true
                        lastLockedDist = adjacentPig.dist
                        onStatusChanged("Re-travando Porco...")
                    }
                    return
                }

                hadLockedTarget = false
                registerKill()
                currentKills++
                onKillCountUpdated(currentKills, killGoal)

                if (currentKills >= killGoal) {
                    stop()
                    onGoalReached()
                    return
                }

                lastActionTime = now
                currentState = State.SCAN_TARGET
                onStatusChanged("Abate ($currentKills/$killGoal) - Próximo!")
                engageBestPig(frame, reachablePigs, now, charX, charY, tileSize)
            }

            State.PATROL -> {
                // Se apareceu porco acessível durante a patrulha, ataca imediatamente
                if (now >= ignorePigsUntil && reachablePigs.isNotEmpty()) {
                    currentState = State.SCAN_TARGET
                    engageBestPig(frame, reachablePigs, now, charX, charY, tileSize)
                    return
                }

                // Se a câmera ainda está andando do passo anterior, espera concluir antes de clicar de novo
                if (cameraMoved && now - lastPatrolTapTime < 1500L) {
                    currentState = State.SCAN_TARGET
                    return
                }

                if (!canTap(now)) return

                if (patrolPointA.x > 0f && patrolPointA.y > 0f && patrolPointB.x > 0f && patrolPointB.y > 0f) {
                    val dest = if (goingToB) patrolPointB else patrolPointA
                    tap(now, dest.x, dest.y, jitter = 5f)
                    goingToB = !goingToB
                    lastActionTime = now
                    lastPatrolTapTime = now
                    currentState = State.SCAN_TARGET
                    onStatusChanged(if (goingToB) "Indo ao Ponto A..." else "Indo ao Ponto B...")
                    return
                }

                val dest = findCleanPatrolTile(frame, charX, charY, tileSize)
                if (dest != null) {
                    tap(now, dest.x, dest.y, jitter = 4f)
                    lastActionTime = now
                    lastPatrolTapTime = now
                    onStatusChanged("Patrulhando (${dirLabel(patrolDirIdx)})...")
                } else {
                    patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
                    sameDirSteps = 0
                    lastActionTime = now
                    onStatusChanged("Procurando Porco...")
                }
                currentState = State.SCAN_TARGET
            }

            State.IDLE -> Unit
        }
    }

    private fun engageBestPig(
        frame: Bitmap,
        reachablePigs: List<PigTarget>,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float
    ) {
        val target = if (now >= ignorePigsUntil) {
            reachablePigs.firstOrNull { it.isLocked } ?: reachablePigs.firstOrNull()
        } else {
            null
        }

        if (target != null) {
            if (!canTap(now)) return

            lastLockedDist = target.dist
            noMoveFrames = 0
            lastPatrolTapTime = 0L
            lastPatrolVecX = 0f; lastPatrolVecY = 0f
            noPigSince = 0L

            // Desconta ~1 tile pois o personagem para adjacente ao porco (mantém a coleira mais fiel)
            val walkedRatio = ((target.dist - tileSize).coerceAtLeast(0f) / target.dist.coerceAtLeast(1f))
            chaseVecX = ((target.x - charX) * walkedRatio) / tileSize
            chaseVecY = ((target.y - charY) * walkedRatio) / tileSize

            if (!target.isLocked) {
                tap(now, target.x, target.y)
            }
            hadLockedTarget = true

            if (target.dist <= tileSize * 1.48f) {
                if (attackButton.x > 0f && attackButton.y > 0f && target.isLocked) {
                    tap(now, attackButton.x, attackButton.y)
                }
                lastActionTime = now
                currentState = State.WAIT_KILL
                onStatusChanged("Atacando Porco...")
            } else {
                val walk = findBestAdjacentWalkTile(frame, target, charX, charY, tileSize)
                if (walk != null) {
                    tapWithJitter(walk.x, walk.y, jitter = 3f)
                    lastWalkTapTime = now
                }
                approachStart = now
                lastProgressTime = now
                bestApproachDist = Float.MAX_VALUE
                lastActionTime = now
                currentState = State.APPROACH
                onStatusChanged("Indo até Porco...")
            }
        } else {
            if (noPigSince == 0L) noPigSince = now
            val waitedEnough = if (now < ignorePigsUntil) {
                now - lastActionTime > 1000L
            } else {
                now - noPigSince > noPigPatrolDelayMs && now - lastActionTime > 1000L
            }
            if (waitedEnough) {
                currentState = State.PATROL
            } else {
                onStatusChanged("Procurando Porco...")
            }
        }
    }

    private fun registerKill() {
        offsetX += chaseVecX
        offsetY += chaseVecY
        chaseVecX = 0f
        chaseVecY = 0f
        noPigSince = 0L
    }

    /** Direção de patrulha que mais aponta de volta para o ponto inicial. */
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
        // Avança 90° nas direções cardinais (nunca reverte 180° direto)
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

    /**
     * Verifica se o personagem está pisando na terra marrom (dentro do cercado)
     * para priorizar patrulha lá dentro sem vazar pelo portão.
     */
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

    /**
     * Detector de cerca de madeira calibrado (ignora pet/montaria e textura de lama).
     */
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
        if (x < w * 0.28f && y < h * 0.16f) return true
        if (x < w * 0.11f && y < h * 0.44f) return true
        if (x < w * 0.24f && y > h * 0.62f) return true
        if (x > w * 0.88f && y < h * 0.25f) return true
        if (x > w * 0.78f && y > h * 0.56f) return true
        return false
    }

    /**
     * Identifica o quadrado imediatamente acima do personagem (que fica coberto pela cabeça/nome do boneco).
     */
    private fun isDirectlyAboveChar(nx: Float, ny: Float, charX: Float, charY: Float, tileSize: Float): Boolean {
        return abs(nx - charX) < tileSize * 0.48f &&
            (charY - ny) in (tileSize * 0.55f)..(tileSize * 1.45f)
    }

    /**
     * Escolhe o quadrado livre imediatamente colado ao porco (1 tile de distância).
     */
    private fun findBestAdjacentWalkTile(
        bitmap: Bitmap,
        pig: PigTarget,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        val offsets = arrayOf(
            Pair(-1f, 0f), Pair(1f, 0f), Pair(0f, -1f), Pair(0f, 1f),
            Pair(-1f, -1f), Pair(1f, -1f), Pair(-1f, 1f), Pair(1f, 1f)
        )

        var bestPoint: PointF? = null
        var bestScore = Float.MAX_VALUE

        for ((ox, oy) in offsets) {
            val nx = pig.x + ox * tileSize
            val ny = pig.y + oy * tileSize

            if (nx < bitmap.width * 0.08f || nx > bitmap.width * 0.90f) continue
            if (ny < bitmap.height * 0.06f || ny > bitmap.height * 0.86f) continue
            if (isInsideUiExclusion(nx, ny, bitmap.width, bitmap.height)) continue

            val distToChar = hypot((nx - charX).toDouble(), (ny - charY).toDouble()).toFloat()
            if (distToChar < tileSize * 0.45f) continue

            val relaxForCharHead = isDirectlyAboveChar(nx, ny, charX, charY, tileSize)
            if (!isCleanWalkableTile(bitmap, nx.toInt(), ny.toInt(), relaxForCharHead)) continue
            if (hasFenceBetween(bitmap, charX, charY, nx, ny, tileSize)) continue

            val diagonalPenalty = if (ox != 0f && oy != 0f) tileSize * 0.12f else 0f
            val score = distToChar + diagonalPenalty

            if (score < bestScore) {
                bestScore = score
                bestPoint = PointF(nx, ny)
            }
        }
        return bestPoint
    }

    /**
     * Patrulha com passos curtos (2.2 tiles), coleira e prioridade para manter-se
     * na terra marrom quando estiver dentro do cercado.
     */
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

        // Se está na terra marrom, tenta primeiro ficar só na terra marrom antes de aceitar grama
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

                        if (!isCleanWalkableTile(bitmap, tx.toInt(), ty.toInt(), relaxForCharHead = false, preferBrown = preferBrown)) {
                            continue
                        }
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
                if (hits >= 2) return true
            }
        }
        return false
    }

    /**
     * Detecta a borda vermelha CONTÍNUA do quadrado de alvo (esquerda, direita e base),
     * ignorando o topo para nunca confundir com o texto vermelho "Porco".
     */
    private fun hasTrueRedTargetBox(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val minR = (tileSize * 0.38f).toInt()
        val maxR = (tileSize * 0.56f).toInt()
        var sidesHit = 0

        // Borda esquerda
        if (hasContinuousRedEdge(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, verticalEdge = true)) {
            sidesHit++
        }
        // Borda direita
        if (hasContinuousRedEdge(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, verticalEdge = true)) {
            sidesHit++
        }
        // Borda inferior (nunca tem texto "Porco")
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

    // Madeira escura real da cerca (b <= 22 e r-g >= 75 evita confundir com pet ou chão)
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
        return r < 55 && g < 95 && b < 55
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
        relaxForCharHead: Boolean = false,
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
            if (isWoodenFence(p) || isPigPink(p) || isWater(p)) return false
            if (!relaxForCharHead && (isTargetRed(p) || isTreeShadowOrDark(p))) return false
            if (isValidGround(p)) validCount++
            if (isBrownGround(p)) brownCount++
        }
        if (relaxForCharHead) return true
        if (preferBrown) return brownCount >= 6
        return validCount >= 6
    }

    private fun tapWithJitter(x: Float, y: Float, jitter: Float = 3f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy)
    }
}
