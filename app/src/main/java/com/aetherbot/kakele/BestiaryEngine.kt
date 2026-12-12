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
                    tapWithJitter(target.x, target.y)
                    if (attackButton.x > 0f && attackButton.y > 0f) {
                        tapWithJitter(attackButton.x, attackButton.y)
                    }
                    lastActionTime = now
                    currentState = State.WAIT_KILL
                    onStatusChanged("Atacando Porco...")
                } else {
                    currentState = State.SCAN_TARGET
                }
            }

            State.WAIT_KILL -> {
                if (now - lastActionTime < 2500L) return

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
                    tapWithJitter(dest.x, dest.y, jitter = 3f)
                    goingToB = !goingToB
                    lastActionTime = now
                    onStatusChanged("Patrulhando cercado...")
                } else {
                    lastActionTime = now
                    onStatusChanged("Procurando Porco...")
                }
                currentState = State.SCAN_TARGET
            }

            State.IDLE -> Unit
        }
    }

    private fun findClosestPig(bitmap: Bitmap): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val centerX = w / 2f
        val centerY = h / 2f

        val startX = (w * 0.25f).toInt()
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
        val radius = (bitmap.width * 0.10f).toInt()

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
