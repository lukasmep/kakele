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

    enum class State { IDLE, SCAN_TARGET, ENGAGE, WAIT_KILL, PATROL }

    var isRunning = false
    var currentState = State.IDLE

    // Configurações do Bestiário
    var killGoal = 10
    var currentKills = 0

    // Coordenadas calibráveis pelo HUD (Minimapa e Botão de Ataque)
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
        onKillCountUpdated(currentKills, killGoal)
        onStatusChanged("Procurando Porco...")
    }

    fun stop() {
        isRunning = false
        currentState = State.IDLE
        onStatusChanged("Parado")
    }

    /**
     * Chame este método no loop do seu serviço (ex.: a cada 400ms) passando o frame atual.
     */
    fun processFrame(frame: Bitmap) {
        if (!isRunning) return
        val now = System.currentTimeMillis()

        when (currentState) {
            State.SCAN_TARGET -> {
                val target = findClosestPig(frame)
                if (target != null) {
                    lastTargetPos = target
                    currentState = State.ENGAGE
                    onStatusChanged("Alvo encontrado")
                } else if (now - lastActionTime > 1200L) {
                    currentState = State.PATROL
                }
            }

            State.ENGAGE -> {
                val target = lastTargetPos
                if (target != null) {
                    tapWithJitter(target.x, target.y)
                    // Se o botão de espadas cruzadas estiver calibrado, clica nele logo após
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
                // Aguarda um intervalo mínimo para o personagem caminhar e matar o porco
                if (now - lastActionTime < 2200L) return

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
                    // Timeout de segurança caso o alvo tenha fugido ou travado
                    lastActionTime = now
                    currentState = State.SCAN_TARGET
                }
            }

            State.PATROL -> {
                val dest = if (goingToB) patrolPointB else patrolPointA
                if (dest.x > 0f && dest.y > 0f) {
                    tapWithJitter(dest.x, dest.y, jitter = 3f)
                    goingToB = !goingToB
                    lastActionTime = now
                    onStatusChanged("Patrulhando cercado...")
                }
                currentState = State.SCAN_TARGET
            }

            State.IDLE -> Unit
        }
    }

    /**
     * Varre a área central da tela procurando o aglomerado rosa do Porco
     * sobre o chão marrom do cercado.
     */
    private fun findClosestPig(bitmap: Bitmap): PointF? {
        val w = bitmap.width
        val h = bitmap.height
        val centerX = w / 2f
        val centerY = h / 2f

        // Margens para ignorar HUD, minimapa e barras inferiores
        val startX = (w * 0.12f).toInt()
        val endX = (w * 0.80f).toInt()
        val startY = (h * 0.15f).toInt()
        val endY = (h * 0.82f).toInt()

        var bestPoint: PointF? = null
        var bestDist = Float.MAX_VALUE

        // Passo de 6px para manter o processamento muito leve no celular
        val step = 6
        for (y in startY until endY step step) {
            for (x in startX until endX step step) {
                val pixel = bitmap.getPixel(x, y)
                if (isPigPink(pixel) && hasBrownGroundNearby(bitmap, x, y)) {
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
        val radius = (bitmap.width * 0.12f).toInt()

        for (y in (cy - radius) until (cy + radius) step 6) {
            for (x in (cx - radius) until (cx + radius) step 6) {
                if (x in 0 until bitmap.width && y in 0 until bitmap.height) {
                    if (isPigPink(bitmap.getPixel(x, y))) return true
                }
            }
        }
        return false
    }

    // Filtro RGB para o rosa vivo do sprite do Porco no Kakele
    private fun isPigPink(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r > 205 && g in 115..175 && b in 125..185 && (r - g) > 45
    }

    // Confirma se há chão marrom do cercado logo abaixo do porco (evita clicar fora da cerca)
    private fun hasBrownGroundNearby(bitmap: Bitmap, x: Int, y: Int): Boolean {
        val checkY = (y + 18).coerceAtMost(bitmap.height - 1)
        val pixel = bitmap.getPixel(x, checkY)
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 95..175 && g in 65..125 && b in 40..90 && r > g && g > b
    }

    private fun tapWithJitter(x: Float, y: Float, jitter: Float = 5f) {
        val jx = x + Random.nextFloat() * (jitter * 2) - jitter
        val jy = y + Random.nextFloat() * (jitter * 2) - jitter
        onTap(jx, jy)
    }
}
