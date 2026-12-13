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
    private var stuckSteps = 0
    private var ignorePigsUntil = 0L

    // Direções de patrulha em loop (Cima, Esquerda, Baixo, Direita + diagonais)
    private val patrolDirs = arrayOf(
        Pair(0f, -2.4f),   // Cima
        Pair(-2.4f, 0f),   // Esquerda
        Pair(0f, 2.4f),    // Baixo
        Pair(2.4f, 0f),    // Direita
        Pair(-2.0f, -2.0f),// Cima-Esquerda
        Pair(2.0f, -2.0f), // Cima-Direita
        Pair(-2.0f, 2.0f), // Baixo-Esquerda
        Pair(2.0f, 2.0f)   // Baixo-Direita
    )
    private var patrolDirIdx = 0
    private var sameDirSteps = 0
    private var lastPatrolTapTime = 0L
    private var prevFrameSig: IntArray? = null

    private val tapGapMs = 350L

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
        stuckSteps = 0
        ignorePigsUntil = 0L
        patrolDirIdx = 0
        sameDirSteps = 0
        prevFrameSig = null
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

    private fun tap(now: Long, x: Float, y: Float, jitter: Float = 4f) {
        tapWithJitter(x, y, jitter)
        lastTapTime = now
    }

    fun processFrame(frame: Bitmap) {
        if (!isRunning) return
        val now = System.currentTimeMillis()

        // 1 tile = 9,2% da altura da tela, personagem no centro (50%, 50%)
        val tileSize = frame.height * 0.092f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        // Detecta se a câmera realmente se moveu desde o último frame (anti-travamento na patrulha)
        val currSig = captureFrameSignature(frame)
        val cameraMoved = prevFrameSig?.let { hasCameraMoved(it, currSig) } ?: true
        prevFrameSig = currSig

        // Se tentou patrulhar no frame anterior e a câmera NÃO andou (cerca/árvore/água), muda de direção na hora
        if (lastPatrolTapTime > 0L && now - lastPatrolTapTime in 800L..2500L && !cameraMoved) {
            patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
            sameDirSteps = 0
            lastPatrolTapTime = 0L
        }

        val allPigs = findAllPigs(frame, charX, charY, tileSize)
        // Permite atacar porcos na lama OU na grama livremente; só ignora se houver cerca de madeira no meio
        val reachablePigs = allPigs.filter { !it.behindFence }

        val lockedPig = allPigs.firstOrNull { it.isLocked }
        val lockedReachable = reachablePigs.firstOrNull { it.isLocked }

        // 1. Confirmação instantânea de abate pela mira vermelha
        if (hadLockedTarget && lockedPig == null && lastLockedDist <= tileSize * 2.25f) {
            hadLockedTarget = false
            lastLockedDist = Float.MAX_VALUE
            stuckSteps = 0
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
                    stuckSteps = 0
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Porco atrás da cerca, patrulhando...")
                    return
                }

                hadLockedTarget = activePig.isLocked

                // Chegou a 1 quadrado (lateral ou diagonal): combate sem clicar duas vezes no alvo
                if (activePig.dist <= tileSize * 1.48f) {
                    if (!activePig.isLocked && canTap(now)) {
                        tap(now, activePig.x, activePig.y)
                        hadLockedTarget = true
                    } else if (attackButton.x > 0f && attackButton.y > 0f && canTap(now)) {
                        tap(now, attackButton.x, attackButton.y)
                    }
                    lastLockedDist = activePig.dist
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                    return
                }

                // Detector de obstáculo real
                if (activePig.isLocked && now - approachStart > 2200L) {
                    if (activePig.dist >= lastLockedDist - (tileSize * 0.25f)) {
                        stuckSteps++
                    } else {
                        stuckSteps = 0
                    }
                }
                lastLockedDist = activePig.dist

                if (stuckSteps >= 3 || now - approachStart > 6000L) {
                    stuckSteps = 0
                    hadLockedTarget = false
                    ignorePigsUntil = now + 2200L
                    patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
                    sameDirSteps = 0
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Obstáculo no caminho, contornando...")
                    return
                }

                if (!activePig.isLocked && canTap(now)) {
                    tap(now, activePig.x, activePig.y)
                    hadLockedTarget = true
                    return
                }

                // Passo até o tile limpo colado ao porco
                if (canTap(now) && now - lastWalkTapTime >= 850L) {
                    val walk = findBestAdjacentWalkTile(frame, activePig, charX, charY, tileSize)
                    if (walk != null) {
                        tap(now, walk.x, walk.y, jitter = 3f)
                        lastWalkTapTime = now
                        onStatusChanged("Andando até Porco...")
                    } else {
                        stuckSteps = 0
                        hadLockedTarget = false
                        ignorePigsUntil = now + 1800L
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
                        stuckSteps = 0
                        currentState = State.APPROACH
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

                if (now - lastActionTime < 850L) return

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
            stuckSteps = 0
            lastPatrolTapTime = 0L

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
                lastActionTime = now
                currentState = State.APPROACH
                onStatusChanged("Indo até Porco...")
            }
        } else if (now - lastActionTime > 1100L) {
            currentState = State.PATROL
        } else {
            onStatusChanged("Procurando Porco...")
        }
    }

    private fun dirLabel(idx: Int): String = when (idx) {
        0 -> "Cima"
        1 -> "Esq"
        2 -> "Baixo"
        3 -> "Dir"
        else -> "Diag"
    }

    /**
     * Captura uma grade leve de 24 pixels no mapa para saber se o personagem realmente andou.
     */
    private fun captureFrameSignature(bitmap: Bitmap): IntArray {
        val w = bitmap.width
        val h = bitmap.height
        val xs = floatArrayOf(0.28f, 0.38f, 0.62f, 0.72f)
        val ys = floatArrayOf(0.24f, 0.36f, 0.64f, 0.76f)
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
        return changed >= 4
    }

    /**
     * Traça 3 linhas paralelas (-14px, 0, +14px) entre o personagem e o destino
     * para detectar cerca de madeira sem vazar pelos vãos entre estacas e sem confundir com a montaria.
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
        if (dist < tileSize * 1.1f) return false

        val startDist = tileSize * 0.65f
        val endDist = dist - tileSize * 0.55f
        if (endDist <= startDist) return false

        // Vetor perpendicular unitário para testar faixa de largura 28px
        val perpX = -dy / dist
        val perpY = dx / dist
        val laneOffsets = floatArrayOf(-14f, 0f, 14f)

        val steps = ((endDist - startDist) / 10f).toInt().coerceAtLeast(3)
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
                    if (fenceHits >= 4) return true
                }
            }
        }
        return false
    }

    private fun isInsideUiExclusion(x: Float, y: Float, w: Int, h: Int): Boolean {
        // Barra de vida/mana no canto superior esquerdo
        if (x < w * 0.28f && y < h * 0.16f) return true
        // Ícones laterais esquerdos (pets/equip)
        if (x < w * 0.11f && y < h * 0.44f) return true
        // D-Pad e engrenagem no canto inferior esquerdo
        if (x < w * 0.24f && y > h * 0.62f) return true
        // Minimapa no canto superior direito
        if (x > w * 0.88f && y < h * 0.25f) return true
        // Botões de ataque/chat no canto inferior direito
        if (x > w * 0.78f && y > h * 0.56f) return true
        return false
    }

    /**
     * Testa os 8 quadrados imediatamente colados ao Porco (1 tile) e escolhe o chão limpo mais próximo
     * (aceita tanto terra marrom quanto grama verde!).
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

            if (!isCleanWalkableTile(bitmap, nx.toInt(), ny.toInt())) continue
            if (hasFenceBetween(bitmap, charX, charY, nx, ny, tileSize)) continue

            val distToChar = hypot((nx - charX).toDouble(), (ny - charY).toDouble()).toFloat()
            if (distToChar < tileSize * 0.45f) continue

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
     * Escolhe um quadrado limpo de patrulha evitando cercas, árvores e água.
     * Gira de direção a cada 3 passos ou imediatamente quando bloqueado, varrendo toda a área.
     */
    private fun findCleanPatrolTile(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        if (sameDirSteps >= 3) {
            patrolDirIdx = (patrolDirIdx + 1) % 4
            sameDirSteps = 0
        }

        for (attempt in patrolDirs.indices) {
            val idx = (patrolDirIdx + attempt) % patrolDirs.size
            val (dx, dy) = patrolDirs[idx]

            for (scale in floatArrayOf(1.0f, 0.72f)) {
                val tx = (charX + dx * scale * tileSize).coerceIn(bitmap.width * 0.12f, bitmap.width * 0.86f)
                val ty = (charY + dy * scale * tileSize).coerceIn(bitmap.height * 0.10f, bitmap.height * 0.82f)
                if (isInsideUiExclusion(tx, ty, bitmap.width, bitmap.height)) continue

                if (!isCleanWalkableTile(bitmap, tx.toInt(), ty.toInt())) continue
                if (hasFenceBetween(bitmap, charX, charY, tx, ty, tileSize)) continue

                if (idx == patrolDirIdx) {
                    sameDirSteps++
                } else {
                    patrolDirIdx = idx
                    sameDirSteps = 1
                }
                return PointF(tx, ty)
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

        // Área ampliada para enxergar porcos na borda superior e esquerda também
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

                val locked = hasRedTargetBoxAround(bitmap, cx.toInt(), cy.toInt(), tileSize)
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
        val d = (tileSize * 0.42f).toInt()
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

    private fun hasRedTargetBoxAround(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val minR = (tileSize * 0.38f).toInt()
        val maxR = (tileSize * 0.56f).toInt()
        var sidesHit = 0

        if (scanLineForRed(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, horizontal = true)) sidesHit++
        if (scanLineForRed(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, horizontal = true)) sidesHit++
        if (scanLineForRed(bitmap, (cy - maxR).coerceAtLeast(0), (cy - minR).coerceAtLeast(0), cx, horizontal = false)) sidesHit++
        if (scanLineForRed(bitmap, (cy + minR).coerceAtMost(h - 1), (cy + maxR).coerceAtMost(h - 1), cx, horizontal = false)) sidesHit++

        return sidesHit >= 2
    }

    private fun scanLineForRed(
        bitmap: Bitmap,
        start: Int,
        end: Int,
        fixedCoord: Int,
        horizontal: Boolean
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        for (v in start..end step 2) {
            for (offset in intArrayOf(-12, 0, 12)) {
                val px = if (horizontal) v else (fixedCoord + offset).coerceIn(0, w - 1)
                val py = if (horizontal) (fixedCoord + offset).coerceIn(0, h - 1) else v
                if (isTargetRed(bitmap.getPixel(px, py))) return true
            }
        }
        return false
    }

    private fun isTargetRed(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 200 && g < 55 && b < 55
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
        return r in 135..255 && g in 75..215 && b in 15..145 && (r - g) in 40..82 && (g - b) >= 45
    }

    private fun isGreenGrass(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g in 115..220 && (g - r) >= 45 && (g - b) >= 65
    }

    private fun isWoodenFence(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 90..200 && g in 35..82 && b <= 45 && (r - g) >= 70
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

    /**
     * Valida um quadrado limpo (sem cerca, sem árvore/sombra escura, sem água e sem porco).
     */
    private fun isCleanWalkableTile(bitmap: Bitmap, x: Int, y: Int): Boolean {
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
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (isWoodenFence(p) || isPigPink(p) || isTargetRed(p) || isTreeShadowOrDark(p) || isWater(p)) {
                return false
            }
            if (isValidGround(p)) validCount++
        }
        return validCount >= 7
    }

    private fun tapWithJitter(x: Float, y: Float, jitter: Float = 4f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy)
    }
}
