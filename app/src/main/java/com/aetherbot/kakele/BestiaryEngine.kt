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
        val isLocked: Boolean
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

    // Direções de patrulha inteligente (Baixo, Direita, Cima, Esquerda)
    private val patrolDirs = arrayOf(
        Pair(0f, 2.5f),
        Pair(2.5f, 0f),
        Pair(0f, -2.5f),
        Pair(-2.5f, 0f)
    )
    private var patrolDirIdx = 0

    private val tapGapMs = 350L

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.SCAN_TARGET
        lastActionTime = System.currentTimeMillis()
        lastTapTime = 0L
        lastWalkTapTime = 0L
        approachStart = 0L
        hadLockedTarget = false
        lastLockedDist = Float.MAX_VALUE
        stuckSteps = 0
        ignorePigsUntil = 0L
        patrolDirIdx = 0
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        currentState = State.IDLE
        hadLockedTarget = false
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

        // Medição exata do vídeo: 1 tile = 9,2% da altura da tela, personagem no centro (50%, 50%)
        val tileSize = frame.height * 0.092f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.50f

        val pigs = findAllPigs(frame, charX, charY, tileSize)
        val lockedPig = pigs.firstOrNull { it.isLocked }

        // 1. Confirmação instantânea de abate pela mira vermelha (mesmo se matou em 1 hit no APPROACH)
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
            engageBestPig(frame, pigs, now, charX, charY, tileSize)
            return
        }

        when (currentState) {
            State.SCAN_TARGET -> {
                engageBestPig(frame, pigs, now, charX, charY, tileSize)
            }

            State.APPROACH -> {
                val activePig = lockedPig ?: pigs.firstOrNull()
                if (activePig == null) {
                    hadLockedTarget = false
                    currentState = State.SCAN_TARGET
                    return
                }

                hadLockedTarget = activePig.isLocked

                // Chegou a 1 quadrado (lateral ou diagonal): entra em combate sem clicar no porco de novo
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

                // Só considera bloqueado por cerca se a mira ainda está travada no mesmo porco e ele não aproximou
                if (activePig.isLocked && now - approachStart > 2200L) {
                    if (activePig.dist >= lastLockedDist - (tileSize * 0.25f)) {
                        stuckSteps++
                    } else {
                        stuckSteps = 0
                    }
                }
                lastLockedDist = activePig.dist

                if (stuckSteps >= 3 || now - approachStart > 6500L) {
                    stuckSteps = 0
                    hadLockedTarget = false
                    ignorePigsUntil = now + 2000L
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Cerca no caminho, contornando...")
                    return
                }

                // Se perdeu a mira enquanto andava, trava de novo
                if (!activePig.isLocked && canTap(now)) {
                    tap(now, activePig.x, activePig.y)
                    hadLockedTarget = true
                    return
                }

                // Manda um novo clique no chão limpo colado ao porco sem interromper a caminhada toda hora
                if (canTap(now) && now - lastWalkTapTime >= 900L) {
                    val walk = findBestAdjacentWalkTile(frame, activePig, charX, charY, tileSize)
                    if (walk != null) {
                        tap(now, walk.x, walk.y, jitter = 3f)
                        lastWalkTapTime = now
                        onStatusChanged("Andando até Porco...")
                    } else {
                        // Todos os 8 lados do porco bloqueados: contorna
                        stuckSteps = 0
                        hadLockedTarget = false
                        ignorePigsUntil = now + 1800L
                        currentState = State.PATROL
                        onStatusChanged("Sem acesso ao Porco, patrulhando...")
                    }
                }
            }

            State.WAIT_KILL -> {
                if (lockedPig != null) {
                    hadLockedTarget = true
                    lastLockedDist = lockedPig.dist

                    // Se o porco se afastou durante o combate, volta a perseguir na hora
                    if (lockedPig.dist > tileSize * 1.55f) {
                        approachStart = now
                        stuckSteps = 0
                        currentState = State.APPROACH
                        onStatusChanged("Perseguindo Porco...")
                        return
                    }

                    // Timeout de segurança caso o alvo tenha travado
                    if (now - lastActionTime > 4200L) {
                        hadLockedTarget = false
                        currentState = State.SCAN_TARGET
                        lastActionTime = now
                    }
                    return
                }

                // Sem mira vermelha após o intervalo mínimo: confirma se sobrou porco colado ou vai pro próximo
                if (now - lastActionTime < 850L) return

                val adjacentPig = pigs.firstOrNull { it.dist <= tileSize * 1.48f }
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
                engageBestPig(frame, pigs, now, charX, charY, tileSize)
            }

            State.PATROL -> {
                if (!canTap(now)) return

                // 1. Se Ponto A e Ponto B estiverem calibrados, alterna entre eles
                if (patrolPointA.x > 0f && patrolPointA.y > 0f && patrolPointB.x > 0f && patrolPointB.y > 0f) {
                    val dest = if (goingToB) patrolPointB else patrolPointA
                    tap(now, dest.x, dest.y, jitter = 5f)
                    goingToB = !goingToB
                    lastActionTime = now
                    currentState = State.SCAN_TARGET
                    onStatusChanged(if (goingToB) "Indo ao Ponto A..." else "Indo ao Ponto B...")
                    return
                }

                // 2. Patrulha inteligente: só clica em chão limpo (lama ou grama), evitando cerca/toco/telhado
                val dest = findCleanPatrolTile(frame, charX, charY, tileSize)
                if (dest != null) {
                    tap(now, dest.x, dest.y, jitter = 4f)
                    lastActionTime = now
                    onStatusChanged("Patrulhando área...")
                } else {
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
        pigs: List<PigTarget>,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float
    ) {
        val target = if (now >= ignorePigsUntil) {
            pigs.firstOrNull { it.isLocked } ?: pigs.firstOrNull()
        } else {
            null
        }

        if (target != null) {
            if (!canTap(now)) return

            lastLockedDist = target.dist
            stuckSteps = 0

            // Só clica no porco se ainda não estiver com a mira vermelha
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
        } else if (now - lastActionTime > 1200L) {
            currentState = State.PATROL
        } else {
            onStatusChanged("Procurando Porco...")
        }
    }

    /**
     * Testa os 8 quadrados imediatamente colados ao Porco (distância exata de 1 tile)
     * e escolhe o quadrado de chão limpo mais próximo do personagem.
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

            if (nx < bitmap.width * 0.14f || nx > bitmap.width * 0.88f) continue
            if (ny < bitmap.height * 0.12f || ny > bitmap.height * 0.84f) continue
            if (nx > bitmap.width * 0.80f && ny < bitmap.height * 0.25f) continue

            if (!isCleanWalkableTile(bitmap, nx.toInt(), ny.toInt())) continue

            val distToChar = hypot((nx - charX).toDouble(), (ny - charY).toDouble()).toFloat()
            // Evita clicar no próprio quadrado onde o personagem já está
            if (distToChar < tileSize * 0.45f) continue

            // Leve preferência pelos 4 lados cardinais (cima/baixo/esq/dir)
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
     * Escolhe um quadrado de chão limpo (lama ou grama) a ~2.5 tiles de distância,
     * testando a direção atual primeiro e girando no sentido horário se houver cerca/obstáculo.
     */
    private fun findCleanPatrolTile(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        for (attempt in patrolDirs.indices) {
            val idx = (patrolDirIdx + attempt) % patrolDirs.size
            val (dx, dy) = patrolDirs[idx]

            // Testa distâncias de 2.6 até 1.6 tiles nessa direção para não clicar em cerca ou toco
            for (scale in floatArrayOf(1.0f, 0.78f, 0.62f)) {
                val tx = (charX + dx * scale * tileSize).coerceIn(bitmap.width * 0.18f, bitmap.width * 0.85f)
                val ty = (charY + dy * scale * tileSize).coerceIn(bitmap.height * 0.16f, bitmap.height * 0.82f)
                if (tx > bitmap.width * 0.80f && ty < bitmap.height * 0.25f) continue

                if (isCleanWalkableTile(bitmap, tx.toInt(), ty.toInt())) {
                    // Avança a direção a cada passo bem-sucedido se bateu perto de borda, ou mantém rodando o cercado
                    patrolDirIdx = if (attempt == 0 && scale == 1.0f) idx else (idx + 1) % patrolDirs.size
                    return PointF(tx, ty)
                }
            }
        }
        patrolDirIdx = (patrolDirIdx + 1) % patrolDirs.size
        return null
    }

    /**
     * Encontra todos os Porcos visíveis, calcula o centro real do sprite de cada um
     * e verifica se ele está com o quadrado vermelho de alvo travado ao redor.
     */
    private fun findAllPigs(
        bitmap: Bitmap,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): List<PigTarget> {
        val w = bitmap.width
        val h = bitmap.height

        val startX = (w * 0.16f).toInt()
        val endX = (w * 0.88f).toInt()
        val startY = (h * 0.12f).toInt()
        val endY = (h * 0.84f).toInt()

        val found = mutableListOf<PigTarget>()
        val minClusterDist = tileSize * 0.65f
        val step = 5

        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                if (x > w * 0.80f && y < h * 0.25f) continue

                val pixel = bitmap.getPixel(x, y)
                if (!isPigPink(pixel)) continue
                if (!isPigPink(bitmap.getPixel((x + 4).coerceAtMost(w - 1), y))) continue

                // Evita duplicar o mesmo porco já agrupado
                if (found.any { abs(it.x - x) < minClusterDist && abs(it.y - y) < minClusterDist }) {
                    continue
                }

                // Calcula o centro real do corpo rosa do porco em uma janela local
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

                // Precisa ter área mínima de rosa (filtra ruído de 2-3 pixels)
                if (count < 8) continue

                val cx = sumX / count
                val cy = (sumY / count + tileSize * 0.08f).coerceAtMost(h - 1f)

                val dist = hypot((cx - charX).toDouble(), (cy - charY).toDouble()).toFloat()
                if (dist < tileSize * 0.45f) continue

                if (!hasValidGroundNearby(bitmap, cx.toInt(), cy.toInt(), tileSize)) continue

                val locked = hasRedTargetBoxAround(bitmap, cx.toInt(), cy.toInt(), tileSize)
                found.add(PigTarget(cx, cy, dist, locked))
            }
        }

        found.sortBy { it.dist }
        return found
    }

    /**
     * Verifica se existe a borda vermelha de alvo travado ao redor do quadrado do Porco.
     * Como só roda ao redor de Porcos já detectados, nunca confunde com o telhado vermelho da casa.
     */
    private fun hasRedTargetBoxAround(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val minR = (tileSize * 0.38f).toInt()
        val maxR = (tileSize * 0.56f).toInt()
        var sidesHit = 0

        // Lado esquerdo
        if (scanLineForRed(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, horizontal = true)) sidesHit++
        // Lado direito
        if (scanLineForRed(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, horizontal = true)) sidesHit++
        // Lado superior
        if (scanLineForRed(bitmap, (cy - maxR).coerceAtLeast(0), (cy - minR).coerceAtLeast(0), cx, horizontal = false)) sidesHit++
        // Lado inferior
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
        return r in 115..205 && g in 70..150 && b in 28..100 && (r - g) > 18 && (g - b) > 15
    }

    private fun isGreenGrass(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g in 90..205 && (g - r) > 18 && (g - b) > 22
    }

    private fun isValidGround(pixel: Int): Boolean = isBrownGround(pixel) || isGreenGrass(pixel)

    /**
     * Garante que o centro do quadrado é chão limpo (sem cerca, toco, árvore, telhado ou água).
     */
    private fun isCleanWalkableTile(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val checks = arrayOf(
            intArrayOf(0, 0),
            intArrayOf(-14, 0),
            intArrayOf(14, 0),
            intArrayOf(0, -14),
            intArrayOf(0, 14)
        )
        for (c in checks) {
            val px = (x + c[0]).coerceIn(0, w - 1)
            val py = (y + c[1]).coerceIn(0, h - 1)
            val p = bitmap.getPixel(px, py)
            if (!isValidGround(p) || isPigPink(p) || isTargetRed(p)) {
                return false
            }
        }
        return true
    }

    private fun hasValidGroundNearby(bitmap: Bitmap, x: Int, y: Int, tileSize: Float): Boolean {
        val d1 = (tileSize * 0.35f).toInt()
        val d2 = (tileSize * 0.55f).toInt()
        val offsets = arrayOf(
            intArrayOf(0, d1),
            intArrayOf(0, d2),
            intArrayOf(-d1, d1 / 2),
            intArrayOf(d1, d1 / 2)
        )
        for (off in offsets) {
            val cx = (x + off[0]).coerceIn(0, bitmap.width - 1)
            val cy = (y + off[1]).coerceIn(0, bitmap.height - 1)
            if (isValidGround(bitmap.getPixel(cx, cy))) {
                return true
            }
        }
        return false
    }

    private fun tapWithJitter(x: Float, y: Float, jitter: Float = 4f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy)
    }
}
