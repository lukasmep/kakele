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

    enum class State { IDLE, SCAN_TARGET, ENGAGE, WAIT_KILL, PATROL }

    var isRunning = false
    var currentState = State.IDLE

    var killGoal = 10
    var currentKills = 0

    // Pontos calibrados no CHÃO do cercado e Botão de Ataque
    var patrolPointA = PointF(0f, 0f)
    var patrolPointB = PointF(0f, 0f)
    var attackButton = PointF(0f, 0f)

    private var goingToB = true
    private var lastActionTime = 0L
    private var lastWalkRetryTime = 0L
    private var lastTargetPos: PointF? = null

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.SCAN_TARGET
        lastActionTime = System.currentTimeMillis()
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        currentState = State.IDLE
        onStatusChanged("Parado")
    }

    fun processFrame(frame: Bitmap) {
        if (!isRunning) return
        val now = System.currentTimeMillis()
        // No Kakele em tela cheia, ~7.5 tiles cabem na altura da tela
        val tileSize = frame.height * 0.135f

        when (currentState) {
            State.SCAN_TARGET -> {
                val target = findClosestPig(frame)
                if (target != null) {
                    lastTargetPos = target
                    currentState = State.ENGAGE
                    onStatusChanged("Porco encontrado!")
                } else if (now - lastActionTime > 2500L) {
                    currentState = State.PATROL
                } else {
                    onStatusChanged("Procurando Porco...")
                }
            }

            State.ENGAGE -> {
                val target = lastTargetPos
                if (target != null) {
                    val centerX = frame.width / 2f
                    val centerY = frame.height / 2f

                    // 1. Toca no porco para travar alvo
                    tapWithJitter(target.x, target.y, jitter = 4f)

                    // 2. Se o porco estiver a mais de 1 tile de distância, toca no chão livre 1 tile antes dele
                    val walkPoint = computeWalkPointNearTarget(frame, target, centerX, centerY, tileSize)
                    if (walkPoint != null) {
                        tapWithJitter(walkPoint.x, walkPoint.y, jitter = 4f)
                    }

                    // 3. Toca no botão de ataque se calibrado
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tapWithJitter(attackButton.x, attackButton.y, jitter = 4f)
                    }

                    lastActionTime = now
                    lastWalkRetryTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged(if (walkPoint != null) "Andando até Porco..." else "Atacando Porco...")
                } else {
                    currentState = State.SCAN_TARGET
                }
            }

            State.WAIT_KILL -> {
                if (now - lastActionTime < 2200L) return

                val pigAdjacent = isPigAdjacent(frame, tileSize)
                if (!pigAdjacent) {
                    // Verifica se ainda existe um porco longe (pode ter se afastado antes de encostar)
                    val farPig = findClosestPig(frame)
                    if (farPig != null && now - lastActionTime < 4500L && now - lastWalkRetryTime > 2000L) {
                        val walkPoint = computeWalkPointNearTarget(
                            frame, farPig, frame.width / 2f, frame.height / 2f, tileSize
                        )
                        if (walkPoint != null) {
                            tapWithJitter(walkPoint.x, walkPoint.y, jitter = 4f)
                            lastWalkRetryTime = now
                            onStatusChanged("Aproximando do Porco...")
                            return
                        }
                    }

                    currentKills++
                    onKillCountUpdated(currentKills, killGoal)

                    if (currentKills >= killGoal) {
                        stop()
                        onGoalReached()
                        return
                    }
                    lastActionTime = now
                    currentState = State.SCAN_TARGET
                    onStatusChanged("Abate confirmado ($currentKills/$killGoal)")
                } else if (now - lastActionTime > 6500L) {
                    lastActionTime = now
                    currentState = State.SCAN_TARGET
                    onStatusChanged("Buscando próximo...")
                }
            }

            State.PATROL -> {
                val dest = if (goingToB) patrolPointB else patrolPointA
                if (dest.x > 0f && dest.y > 0f) {
                    tapWithJitter(dest.x, dest.y, jitter = 6f)
                    goingToB = !goingToB
                    lastActionTime = now
                    onStatusChanged("Andando no cercado...")
                } else {
                    val randomGround = findBrownGroundTile(frame, goingToB, tileSize)
                    if (randomGround != null) {
                        tapWithJitter(randomGround.x, randomGround.y, jitter = 5f)
                        goingToB = !goingToB
                        onStatusChanged("Patrulhando cercado...")
                    } else {
                        onStatusChanged("Procurando Porco...")
                    }
                    lastActionTime = now
                }
                currentState = State.SCAN_TARGET
            }

            State.IDLE -> Unit
        }
    }

    /**
     * Calcula um tile de chão livre 1 tile inteiro antes do porco (na direção do personagem),
     * proporcional à resolução da tela, evitando clicar em cima do porco ou do próprio boneco.
     */
    private fun computeWalkPointNearTarget(
        bitmap: Bitmap,
        target: PointF,
        centerX: Float,
        centerY: Float,
        tileSize: Float
    ): PointF? {
        val dx = target.x - centerX
        val dy = target.y - centerY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        // Se já estiver colado (1 tile ou diagonal), não precisa caminhar
        if (dist <= tileSize * 1.45f) return null

        // Recua 1 tile inteiro a partir do porco para cair no chão livre antes dele
        val walkDist = (dist - tileSize).coerceAtLeast(tileSize * 0.9f)
        val ratio = (walkDist / dist).coerceIn(0.25f, 0.85f)
        val wx = (centerX + dx * ratio).coerceIn(0f, bitmap.width - 1f)
        val wy = (centerY + dy * ratio).coerceIn(0f, bitmap.height - 1f)

        // Se o ponto calculado caiu em cima de outro porco, desloca lateralmente para um tile livre
        if (isPigPink(bitmap.getPixel(wx.toInt(), wy.toInt()))) {
            val perpX = -dy / dist
            val perpY = dx / dist
            val alt1X = (wx + perpX * tileSize * 0.7f).coerceIn(0f, bitmap.width - 1f)
            val alt1Y = (wy + perpY * tileSize * 0.7f).coerceIn(0f, bitmap.height - 1f)
            if (isBrownGround(bitmap.getPixel(alt1X.toInt(), alt1Y.toInt()))) {
                return PointF(alt1X, alt1Y)
            }
            val alt2X = (wx - perpX * tileSize * 0.7f).coerceIn(0f, bitmap.width - 1f)
            val alt2Y = (wy - perpY * tileSize * 0.7f).coerceIn(0f, bitmap.height - 1f)
            return PointF(alt2X, alt2Y)
        }

        return PointF(wx, wy)
    }

    private fun findBrownGroundTile(bitmap: Bitmap, preferBottom: Boolean, tileSize: Float): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val cx = w / 2f
        val cy = h / 2f
        val startX = (w * 0.28f).toInt()
        val endX = (w * 0.62f).toInt()
        val startY = if (preferBottom) (h * 0.58f).toInt() else (h * 0.22f).toInt()
        val endY = if (preferBottom) (h * 0.80f).toInt() else (h * 0.42f).toInt()

        for (y in startY until endY step 24) {
            for (x in startX until endX step 24) {
                val dist = hypot((x - cx).toDouble(), (y - cy).toDouble()).toFloat()
                if (dist >= tileSize * 1.2f && isBrownGround(bitmap.getPixel(x, y))) {
                    return PointF(x.toFloat(), y.toFloat())
                }
            }
        }
        return null
    }

    private fun findClosestPig(bitmap: Bitmap): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val centerX = w / 2f
        val centerY = h / 2f

        val startX = (w * 0.20f).toInt()
        val endX = (w * 0.78f).toInt()
        val startY = (h * 0.14f).toInt()
        val endY = (h * 0.85f).toInt()

        var bestPoint: PointF? = null
        var bestDist = Float.MAX_VALUE

        val step = 4
        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                val pixel = bitmap.getPixel(x, y)
                if (isPigPink(pixel) &&
                    isPigPink(bitmap.getPixel((x + 3).coerceAtMost(w - 1), y)) &&
                    hasBrownGroundNearby(bitmap, x, y)
                ) {
                    val dist = hypot((x - centerX).toDouble(), (y - centerY).toDouble()).toFloat()
                    if (dist < bestDist) {
                        bestDist = dist
                        bestPoint = PointF(x.toFloat(), y.toFloat())
                    }
                }
            }
        }
        return bestPoint
    }

    // Checa apenas os 8 tiles imediatamente ao redor do personagem (usando altura/tileSize)
    private fun isPigAdjacent(bitmap: Bitmap, tileSize: Float): Boolean {
        val cx = bitmap.width / 2
        val cy = bitmap.height / 2
        val radius = (tileSize * 1.45f).toInt()

        for (y in (cy - radius) until (cy + radius) step 4) {
            for (x in (cx - radius) until (cx + radius) step 4) {
                if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                    if (isPigPink(bitmap.getPixel(x, y))) return true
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

    private fun hasBrownGroundNearby(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val offsets = arrayOf(
            intArrayOf(0, 28),
            intArrayOf(0, 42),
            intArrayOf(-24, 20),
            intArrayOf(24, 20)
        )
        for (off in offsets) {
            val cx = (x + off[0]).coerceIn(0, bitmap.width - 1)
            val cy = (y + off[1]).coerceIn(0, bitmap.height - 1)
            if (isBrownGround(bitmap.getPixel(cx, cy))) {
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
