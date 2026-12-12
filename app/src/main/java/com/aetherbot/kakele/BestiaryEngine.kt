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
                    tapWithJitter(target.x, target.y)

                    // 2. Toca no chão ao lado do porco (em direção ao personagem) para andar até ele
                    val walkPoint = computeWalkPointNearTarget(target, centerX, centerY)
                    if (walkPoint != null) {
                        tapWithJitter(walkPoint.x, walkPoint.y, jitter = 3f)
                    }

                    // 3. Toca no botão de ataque se calibrado
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tapWithJitter(attackButton.x, attackButton.y)
                    }

                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Indo atacar Porco...")
                } else {
                    currentState = State.SCAN_TARGET
                }
            }

            State.WAIT_KILL -> {
                if (now - lastActionTime < 2600L) return

                val stillHasPigNearCenter = isPigNearCenter(frame)
                if (!stillHasPigNearCenter) {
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
                    // Fallback: se não calibrou Ponto A/B, anda para um tile marrom dentro do cercado
                    val randomGround = findBrownGroundTile(frame, goingToB)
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
     * Calcula um tile livre logo antes do porco (na direção do personagem)
     * para o boneco caminhar até encostar no alvo.
     */
    private fun computeWalkPointNearTarget(target: PointF, centerX: Float, centerY: Float): PointF? {
        val dx = target.x - centerX
        val dy = target.y - centerY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        // Se já estiver colado no porco, não precisa andar
        if (dist < 75f) return null

        val stopOffset = 55f
        val ratio = ((dist - stopOffset) / dist).coerceIn(0.2f, 0.9f)
        return PointF(centerX + dx * ratio, centerY + dy * ratio)
    }

    private fun findBrownGroundTile(bitmap: Bitmap, preferBottom: Boolean): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (w * 0.30f).toInt()
        val endX = (w * 0.65f).toInt()
        val startY = if (preferBottom) (h * 0.55f).toInt() else (h * 0.25f).toInt()
        val endY = if (preferBottom) (h * 0.78f).toInt() else (h * 0.48f).toInt()

        for (y in startY until endY step 24) {
            for (x in startX until endX step 24) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r in 105..195 && g in 65..140 && b in 25..95 && r > g && g > b) {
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
        val startY = (h * 0.15f).toInt()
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

    private fun isPigNearCenter(bitmap: Bitmap): Boolean {
        val cx = bitmap.width / 2
        val cy = bitmap.height / 2
        val radius = (bitmap.width * 0.14f).toInt()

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
            val p = bitmap.getPixel(cx, cy)
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            if (r in 85..205 && g in 50..150 && b in 20..105 && r > g && g > b) {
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
