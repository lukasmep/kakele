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

    enum class State { IDLE, SCAN_TARGET, ENGAGE, APPROACH, WAIT_KILL, PATROL }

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
    private var lastTapTime = 0L
    private var approachStart = 0L
    private var lastTargetPos: PointF? = null

    private val tapGapMs = 450L

    fun start(goal: Int) {
        killGoal = goal
        currentKills = 0
        isRunning = true
        currentState = State.SCAN_TARGET
        lastActionTime = System.currentTimeMillis()
        lastTapTime = 0L
        approachStart = 0L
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

        // Tamanho real de 1 tile (~6,8% da altura da tela) e posição do personagem (46% da altura)
        val tileSize = frame.height * 0.068f
        val charX = frame.width / 2f
        val charY = frame.height * 0.46f

        when (currentState) {
            State.SCAN_TARGET -> {
                val target = findClosestPig(frame, charX, charY)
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
                if (target == null) {
                    currentState = State.SCAN_TARGET
                    return
                }
                if (!canTap(now)) return

                // Seleciona o alvo primeiro e passa para a aproximação no próximo frame
                tap(now, target.x, target.y)
                approachStart = now
                currentState = State.APPROACH
                onStatusChanged("Alvo travado")
            }

            State.APPROACH -> {
                if (!canTap(now)) return

                if (now - approachStart > 8000L) {
                    currentState = State.SCAN_TARGET
                    lastActionTime = now
                    onStatusChanged("Buscando outro Porco...")
                    return
                }

                val pig = findClosestPig(frame, charX, charY)
                if (pig == null) {
                    currentState = State.SCAN_TARGET
                    return
                }

                val walk = computeWalkPointNearTarget(frame, pig, charX, charY, tileSize)
                if (walk != null) {
                    tap(now, walk.x, walk.y)
                    onStatusChanged("Andando até Porco...")
                } else {
                    // Chegou a 1 tile (ou diagonal): ataca e aguarda o abate
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tap(now, attackButton.x, attackButton.y)
                    } else {
                        tap(now, pig.x, pig.y)
                    }
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                }
            }

            State.WAIT_KILL -> {
                if (now - lastActionTime < 1500L) return

                val adjacent = isPigAdjacent(frame, tileSize, charX, charY)
                if (adjacent) {
                    if (now - lastActionTime > 15000L) {
                        currentState = State.SCAN_TARGET
                        lastActionTime = now
                        return
                    }
                    if (canTap(now) && attackButton.x > 0f && attackButton.y > 0f && (now - lastTapTime) > 2500L) {
                        tap(now, attackButton.x, attackButton.y)
                    }
                    return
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
            }

            State.PATROL -> {
                if (!canTap(now)) return

                val dest = if (goingToB) patrolPointB else patrolPointA
                if (dest.x > 0f && dest.y > 0f) {
                    tap(now, dest.x, dest.y, jitter = 6f)
                    goingToB = !goingToB
                    lastActionTime = now
                    onStatusChanged("Andando no cercado...")
                } else {
                    val randomGround = findBrownGroundTile(frame, goingToB, charX, charY, tileSize)
                    if (randomGround != null) {
                        tap(now, randomGround.x, randomGround.y, jitter = 5f)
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
     * Calcula um tile livre 1 tile antes do porco (na direção do personagem).
     * Devolve null quando o porco já está adjacente (<= 1.45 * tileSize).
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

        if (dist <= tileSize * 1.45f) return null

        val walkDist = (dist - tileSize).coerceAtLeast(tileSize * 0.9f)
        val ratio = (walkDist / dist).coerceIn(0.25f, 0.85f)
        val wx = (charX + dx * ratio).coerceIn(0f, bitmap.width - 1f)
        val wy = (charY + dy * ratio).coerceIn(0f, bitmap.height - 1f)

        if (isPigPink(bitmap.getPixel(wx.toInt(), wy.toInt()))) {
            val perpX = -dy / dist
            val perpY = dx / dist
            val alt1X = (wx + perpX * tileSize * 0.8f).coerceIn(0f, bitmap.width - 1f)
            val alt1Y = (wy + perpY * tileSize * 0.8f).coerceIn(0f, bitmap.height - 1f)
            if (isBrownGround(bitmap.getPixel(alt1X.toInt(), alt1Y.toInt()))) {
                return PointF(alt1X, alt1Y)
            }
            val alt2X = (wx - perpX * tileSize * 0.8f).coerceIn(0f, bitmap.width - 1f)
            val alt2Y = (wy - perpY * tileSize * 0.8f).coerceIn(0f, bitmap.height - 1f)
            return PointF(alt2X, alt2Y)
        }

        return PointF(wx, wy)
    }

    private fun findBrownGroundTile(
        bitmap: Bitmap,
        preferBottom: Boolean,
        charX: Float,
        charY: Float,
        tileSize: Float
    ): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val startX = (w * 0.28f).toInt()
        val endX = (w * 0.62f).toInt()
        val startY = if (preferBottom) (h * 0.56f).toInt() else (h * 0.22f).toInt()
        val endY = if (preferBottom) (h * 0.78f).toInt() else (h * 0.40f).toInt()

        for (y in startY until endY step 24) {
            for (x in startX until endX step 24) {
                val dist = hypot((x - charX).toDouble(), (y - charY).toDouble()).toFloat()
                if (dist >= tileSize * 1.5f && isBrownGround(bitmap.getPixel(x, y))) {
                    return PointF(x.toFloat(), y.toFloat())
                }
            }
        }
        return null
    }

    private fun findClosestPig(bitmap: Bitmap, charX: Float, charY: Float): PointF? {
        val w = bitmap.width
        val h = bitmap.height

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
                    val dist = hypot((x - charX).toDouble(), (y - charY).toDouble()).toFloat()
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
        val radius = (tileSize * 1.5f).toInt()
        for (y in (cy.toInt() - radius) until (cy.toInt() + radius) step 3) {
            for (x in (cx.toInt() - radius) until (cx.toInt() + radius) step 3) {
                if (x in 0 until bitmap.width && y in 0 until bitmap.height &&
                    isPigPink(bitmap.getPixel(x, y))
                ) {
                    return true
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
