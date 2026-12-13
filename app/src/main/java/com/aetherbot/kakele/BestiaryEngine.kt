package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import kotlin.math.hypot
import kotlin.random.Random

class BestiaryEngine(
    private val onTap: (x: Float, y: Float) -> Unit,
    private val onKillCountUpdated: (current: Int, goal: Int) -> Unit,
    private val onGoalReached: () -> Unit,
    private val onStatusChanged: (status: String) -> Unit
) {

    enum class State { IDLE, SCAN_TARGET, APPROACH, WAIT_KILL, PATROL }

    var isRunning = false
    var currentState = State.IDLE

    var killGoal = 10
    var currentKills = 0

    // Pontos opcionais calibrados no HUD
    var patrolPointA = PointF(0f, 0f)
    var patrolPointB = PointF(0f, 0f)
    var attackButton = PointF(0f, 0f)

    private var lastActionTime = 0L
    private var lastTapTime = 0L
    private var approachStart = 0L
    private var lastTargetDist = Float.MAX_VALUE
    private var stuckSteps = 0

    private val tapGapMs = 350L

    // Rota em loop: cercado marrom -> portão de baixo -> contorna direita -> sobe pela grama -> volta ao cercado
    private val patrolSteps = arrayOf(
        Pair(0f, 2.8f),    // 1. Desce até o portão do cercado
        Pair(2.0f, 1.4f),  // 2. Sai do portão para baixo-direita
        Pair(2.4f, -0.4f), // 3. Contorna a cerca para a direita
        Pair(0.4f, -2.8f), // 4. Sobe pelo corredor de grama
        Pair(0f, -2.8f),   // 5. Sobe até a grama lá em cima
        Pair(0f, 2.8f),    // 6. Começa a descer pela grama
        Pair(-0.4f, 2.8f), // 7. Desce até o canto inferior direito
        Pair(-2.4f, 0.4f), // 8. Volta para a esquerda até o portão
        Pair(-2.0f, -1.4f),// 9. Alinha com o portão
        Pair(0f, -2.8f)    // 10. Entra de volta no cercado marrom
    )
    private var patrolIndex = 0
    private var ignorePigsUntil = 0L

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.SCAN_TARGET
        lastActionTime = System.currentTimeMillis()
        lastTapTime = 0L
        approachStart = 0L
        patrolIndex = 0
        stuckSteps = 0
        ignorePigsUntil = 0L
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        currentState = State.IDLE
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

        // Tamanho real de 1 tile no Kakele (~8,7% da altura da tela) e centro do personagem
        val tileSize = frame.height * 0.087f
        val charX = frame.width * 0.50f
        val charY = frame.height * 0.49f

        when (currentState) {
            State.SCAN_TARGET -> {
                scanAndEngageImmediately(frame, now, charX, charY, tileSize)
            }

            State.APPROACH -> {
                if (!canTap(now)) return

                if (now - approachStart > 5500L) {
                    ignorePigsUntil = now + 2000L
                    currentState = State.PATROL
                    lastActionTime = now
                    onStatusChanged("Contornando cerca...")
                    return
                }

                val pig = findClosestPig(frame, charX, charY, tileSize)
                if (pig == null) {
                    currentState = State.SCAN_TARGET
                    return
                }

                val dist = hypot((pig.x - charX).toDouble(), (pig.y - charY).toDouble()).toFloat()

                // Já está a 1 tile (ou diagonal): entra em combate sem clicar no porco de novo (evita destravar mira)
                if (dist <= tileSize * 1.48f) {
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tap(now, attackButton.x, attackButton.y)
                    }
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                    return
                }

                // Se deu passos mas não aproximou, provavelmente há uma cerca separando
                if (now - approachStart > 1800L && dist >= lastTargetDist - (tileSize * 0.25f)) {
                    stuckSteps++
                    if (stuckSteps >= 2) {
                        stuckSteps = 0
                        ignorePigsUntil = now + 2000L
                        currentState = State.PATROL
                        lastActionTime = now
                        onStatusChanged("Cerca no caminho, contornando...")
                        return
                    }
                } else {
                    stuckSteps = 0
                }
                lastTargetDist = dist

                val walk = computeWalkPointNearTarget(frame, pig, charX, charY, tileSize)
                if (walk != null) {
                    tap(now, walk.x, walk.y)
                    onStatusChanged("Andando até Porco...")
                } else {
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tap(now, attackButton.x, attackButton.y)
                    }
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                }
            }

            State.WAIT_KILL -> {
                // Tempo mínimo curto (900ms) pois o personagem mata o porco com 1 hit (80 de dano)
                if (now - lastActionTime < 900L) return

                val adjacent = isPigAdjacent(frame, tileSize, charX, charY)
                if (adjacent) {
                    // Timeout de segurança caso o alvo tenha perdido a mira
                    if (now - lastActionTime > 3200L) {
                        val pig = findClosestPig(frame, charX, charY, tileSize)
                        if (pig != null && canTap(now)) {
                            tap(now, pig.x, pig.y)
                            lastActionTime = now
                            onStatusChanged("Re-travando Porco...")
                            return
                        }
                        currentState = State.SCAN_TARGET
                        lastActionTime = now
                        return
                    }
                    return
                }

                // Porco colado sumiu: confirma abate e JÁ busca o próximo no MESMO frame!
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
                scanAndEngageImmediately(frame, now, charX, charY, tileSize)
            }

            State.PATROL -> {
                if (!canTap(now)) return

                // Se calibrou Ponto A/B manualmente, alterna entre eles; senão usa a rota do cercado
                val step = patrolSteps[patrolIndex]
                val tx = (charX + step.first * tileSize).coerceIn(frame.width * 0.18f, frame.width * 0.85f)
                val ty = (charY + step.second * tileSize).coerceIn(frame.height * 0.16f, frame.height * 0.82f)

                tap(now, tx, ty, jitter = 5f)
                patrolIndex = (patrolIndex + 1) % patrolSteps.size
                lastActionTime = now
                currentState = State.SCAN_TARGET
                onStatusChanged("Seguindo rota (${patrolIndex}/${patrolSteps.size})...")
            }

            State.IDLE -> Unit
        }
    }

    /**
     * Procura o porco mais próximo e já dispara o toque no MESMO frame (zero atraso entre abates).
     */
    private fun scanAndEngageImmediately(
        frame: Bitmap,
        now: Long,
        charX: Float,
        charY: Float,
        tileSize: Float
    ) {
        val target = if (now >= ignorePigsUntil) findClosestPig(frame, charX, charY, tileSize) else null
        if (target != null) {
            if (!canTap(now)) return

            val dist = hypot((target.x - charX).toDouble(), (target.y - charY).toDouble()).toFloat()
            lastTargetDist = dist
            stuckSteps = 0

            // 1. Trava alvo no porco
            tap(now, target.x, target.y)

            if (dist <= tileSize * 1.48f) {
                // Já está a 1 tile: entra direto em combate (não precisa esperar APPROACH)
                lastActionTime = now
                currentState = State.WAIT_KILL
                onStatusChanged("Atacando Porco...")
            } else {
                // Está a 2+ tiles: já manda o toque no chão logo em seguida na fila do BotService
                val walk = computeWalkPointNearTarget(frame, target, charX, charY, tileSize)
                if (walk != null) {
                    tapWithJitter(walk.x, walk.y, jitter = 4f)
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
     * Calcula o tile livre exatamente a 1 quadrado do porco (na direção do personagem),
     * evitando parar a 2 quadrados de distância.
     */
    private fun computeWalkPointNearTarget(
        bitmap: Bitmap,
        target: PointF,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        val dx = target.x - charX
        val dy = target.y - charY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // Já está a 1 tile (horizontal, vertical ou diagonal)
        if (dist <= tileSize * 1.48f) return null

        // Recua 0.85 tile a partir do porco para cair bem no centro do tile imediatamente ao lado dele
        val walkDist = (dist - tileSize * 0.85f).coerceAtLeast(tileSize * 0.95f)
        val ratio = (walkDist / dist).coerceIn(0.30f, 0.90f)
        val wx = (charX + dx * ratio).coerceIn(0f, bitmap.width - 1f)
        val wy = (charY + dy * ratio).coerceIn(0f, bitmap.height - 1f)

        // Se o tile calculado tiver outro porco em cima, desvia para o tile livre ao lado
        if (isPigPink(bitmap.getPixel(wx.toInt(), wy.toInt()))) {
            val perpX = -dy / dist
            val perpY = dx / dist
            val alt1X = (wx + perpX * tileSize * 0.9f).coerceIn(0f, bitmap.width - 1f)
            val alt1Y = (wy + perpY * tileSize * 0.9f).coerceIn(0f, bitmap.height - 1f)
            if (isValidGround(bitmap.getPixel(alt1X.toInt(), alt1Y.toInt()))) {
                return PointF(alt1X, alt1Y)
            }
            val alt2X = (wx - perpX * tileSize * 0.9f).coerceIn(0f, bitmap.width - 1f)
            val alt2Y = (wy - perpY * tileSize * 0.9f).coerceIn(0f, bitmap.height - 1f)
            return PointF(alt2X, alt2Y)
        }

        return PointF(wx, wy)
    }

    private fun findClosestPig(bitmap: Bitmap, charX: Float, charY: Float, tileSize: Float): PointF? {
        val w = bitmap.width
        val h = bitmap.height

        val startX = (w * 0.16f).toInt()
        val endX = (w * 0.88f).toInt()
        val startY = (h * 0.12f).toInt()
        val endY = (h * 0.84f).toInt()

        var bestPoint: PointF? = null
        var bestDist = Float.MAX_VALUE

        val step = 4
        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                // Ignora minimapa no canto superior direito
                if (x > w * 0.80f && y < h * 0.25f) continue

                val dist = hypot((x - charX).toDouble(), (y - charY).toDouble()).toFloat()
                // Ignora pixels no próprio corpo do personagem
                if (dist < tileSize * 0.45f) continue

                val pixel = bitmap.getPixel(x, y)
                if (isPigPink(pixel) &&
                    isPigPink(bitmap.getPixel((x + 3).coerceAtMost(w - 1), y)) &&
                    hasValidGroundNearby(bitmap, x, y)
                ) {
                    if (dist < bestDist) {
                        bestDist = dist
                        bestPoint = PointF(x.toFloat(), y.toFloat())
                    }
                }
            }
        }
        return bestPoint
    }

    private fun isPigAdjacent(bitmap: Bitmap, tileSize: Float, cx: Float, cy: Float): Boolean {
        val radius = (tileSize * 1.48f).toInt()
        val minSelfDist = tileSize * 0.45f
        var pinkHits = 0

        for (y in (cy.toInt() - radius) until (cy.toInt() + radius) step 3) {
            for (x in (cx.toInt() - radius) until (cx.toInt() + radius) step 3) {
                if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                    val dist = hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat()
                    if (dist < minSelfDist) continue
                    if (isPigPink(bitmap.getPixel(x, y))) {
                        pinkHits++
                        if (pinkHits >= 3) return true
                    }
                }
            }
        }
        return false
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
        return r in 85..205 && g in 50..150 && b in 20..105 && r > g && g > b
    }

    private fun isGreenGrass(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return g in 80..200 && g > r + 15 && g > b + 20
    }

    private fun isValidGround(pixel: Int): Boolean = isBrownGround(pixel) || isGreenGrass(pixel)

    private fun hasValidGroundNearby(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val offsets = arrayOf(
            intArrayOf(0, 26),
            intArrayOf(0, 40),
            intArrayOf(-24, 18),
            intArrayOf(24, 18)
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
