package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Módulo de rastreamento em tempo real do minigame de Pesca (Kakele).
 *
 * Calibrado para o aquário padrão e ampliado:
 * - Tudo no cenário (areia, algas, baú, coral vermelho e silhuetas de fundo) é estático.
 * - Apenas o PEIXE (alvo real) e o CÍRCULO BRANCO (com a isca vermelha) se movem.
 * - Usa fundo de referência adaptativo + contraste local + janela de pico 5x5
 *   (evita fantasma do 1º frame e ruídos isolados) + máscara do anel branco e da isca
 *   + predição curta de velocidade (vx, vy) e zona morta anti-tremedeira.
 */
class FishingTracker(
    // ROI normalizada padrão do aquário ampliado (fallback caso a detecção dinâmica não ache o X)
    var roiLeftFrac: Float = 0.295f,
    var roiTopFrac: Float = 0.205f,
    var roiRightFrac: Float = 0.705f,
    var roiBottomFrac: Float = 0.735f,
    // Tolerância de diferença de cor por canal para considerar pixel em movimento
    var diffThreshold: Int = 32,
    // Zona morta em relação ao raio do círculo branco (evita tremedeira quando o peixe já está no centro)
    var deadzoneRatio: Float = 0.34f,
    // Fator de antecipação da velocidade (0.0 = sem predição, 0.38 = clica levemente à frente do peixe)
    var leadFactor: Float = 0.38f
) {

    data class PointF(val x: Float, val y: Float)

    data class TrackResult(
        val fishPos: PointF?,
        val predictedPos: PointF?,
        val circleCenter: PointF?,
        val circleRadius: Float,
        val shouldClick: Boolean,
        val clickTarget: PointF?,
        val distanceToCircle: Float,
        val holdMs: Long,
        val minDelayMs: Long,
        val isCalibrating: Boolean = false
    )

    private var refPixels: IntArray? = null
    private var refW: Int = 0
    private var refH: Int = 0
    private var framesSeen: Int = 0

    // Memória curta para cálculo de velocidade do peixe (predição)
    private var lastFishPos: PointF? = null
    private var lastFishTimeMs: Long = 0L
    private var velX: Float = 0f // px/ms
    private var velY: Float = 0f // px/ms
    private var lostFrames: Int = 0

    fun reset() {
        refPixels = null
        refW = 0
        refH = 0
        framesSeen = 0
        resetMotionState()
    }

    /**
     * Limpa apenas a velocidade/posição do peixe anterior mantendo o fundo limpo aprendido,
     * para o próximo peixe começar a ser rastreado em 0ms.
     */
    fun resetMotionState() {
        lastFishPos = null
        lastFishTimeMs = 0L
        velX = 0f
        velY = 0f
        lostFrames = 0
    }

    fun getAquariumRect(screenW: Int, screenH: Int): Rect {
        val left = (screenW * roiLeftFrac).toInt().coerceIn(0, screenW - 1)
        val top = (screenH * roiTopFrac).toInt().coerceIn(0, screenH - 1)
        val right = (screenW * roiRightFrac).toInt().coerceIn(left + 1, screenW)
        val bottom = (screenH * roiBottomFrac).toInt().coerceIn(top + 1, screenH)
        return Rect(left, top, right, bottom)
    }

    /**
     * Processa o frame atual do minigame de pesca e retorna onde clicar (ou null se já estiver no centro).
     */
    fun processFrame(frame: Bitmap, nowMs: Long, customRect: Rect? = null): TrackResult {
        val rect = customRect ?: getAquariumRect(frame.width, frame.height)
        val rw = rect.width().coerceAtLeast(1)
        val rh = rect.height().coerceAtLeast(1)
        // Grade fixa leve (~72x44) independente da resolução da tela (~4-8ms por frame)
        val sw = 72
        val sh = 44

        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        val cur = IntArray(sw * sh)
        try {
            crop = Bitmap.createBitmap(
                frame,
                rect.left.coerceIn(0, frame.width - 1),
                rect.top.coerceIn(0, frame.height - 1),
                rw.coerceAtMost(frame.width - rect.left.coerceIn(0, frame.width - 1)),
                rh.coerceAtMost(frame.height - rect.top.coerceIn(0, frame.height - 1))
            )
            scaled = Bitmap.createScaledBitmap(crop, sw, sh, false)
            scaled.getPixels(cur, 0, sw, 0, 0, sw, sh)
        } finally {
            runCatching { scaled?.recycle() }
            runCatching { crop?.recycle() }
        }

        if (refPixels == null || refW != sw || refH != sh) {
            refPixels = cur.copyOf()
            refW = sw
            refH = sh
            framesSeen = 1
            return TrackResult(
                fishPos = null,
                predictedPos = null,
                circleCenter = null,
                circleRadius = min(rw, rh) * 0.10f,
                shouldClick = false,
                clickTarget = null,
                distanceToCircle = Float.MAX_VALUE,
                holdMs = 30L,
                minDelayMs = 75L,
                isCalibrating = true
            )
        }

        framesSeen++
        val ref = refPixels!!

        // 1) Localiza o círculo branco (anel de alto brilho e baixa saturação)
        var whiteSumX = 0.0
        var whiteSumY = 0.0
        var whiteCount = 0
        var minWX = sw
        var maxWX = 0
        var minWY = sh
        var maxWY = 0

        for (y in 0 until sh) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                val c = cur[rowOff + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r > 218 && g > 218 && b > 218) {
                    whiteSumX += x
                    whiteSumY += y
                    whiteCount++
                    if (x < minWX) minWX = x
                    if (x > maxWX) maxWX = x
                    if (y < minWY) minWY = y
                    if (y > maxWY) maxWY = y
                }
            }
        }

        val circleCenterScaled: PointF?
        val circleRadiusScaled: Float
        if (whiteCount >= 6) {
            val cx = (whiteSumX / whiteCount).toFloat()
            val cy = (whiteSumY / whiteCount).toFloat()
            val estRadius = max(maxWX - minWX, maxWY - minWY) / 2f
            circleCenterScaled = PointF(cx, cy)
            circleRadiusScaled = estRadius.coerceIn(5f, min(sw, sh) * 0.28f)
        } else {
            circleCenterScaled = null
            circleRadiusScaled = min(sw, sh) * 0.12f
        }

        // 2) Mapa de pontuação de pixels do PEIXE (diferença contra fundo + contraste local)
        //    Mascara apenas o anel branco e a isca vermelha no miolo do círculo.
        val scores = FloatArray(sw * sh)
        val minDiff = diffThreshold * 2

        for (y in 1 until sh - 1) {
            val rowOff = y * sw
            val yUp = (y - 2).coerceAtLeast(0) * sw
            val yDn = (y + 2).coerceAtMost(sh - 1) * sw
            for (x in 1 until sw - 1) {
                val idx = rowOff + x
                val c = cur[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                // Ignora pixels brancos puros do anel
                if (r > 215 && g > 215 && b > 215) continue

                // Ignora o anel branco e a minhoca vermelha no centro do círculo
                if (circleCenterScaled != null) {
                    val d = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    val onRing = abs(d - circleRadiusScaled) <= 2.4f
                    val onWorm = d <= circleRadiusScaled * 0.42f && (r > b + 12 || (r < 75 && g < 75 && b < 85))
                    if (onRing || onWorm) continue
                }

                // Contraste local elimina "fantasma" de água vazia onde o peixe estava no 1º frame
                val xLt = (x - 2).coerceAtLeast(0)
                val xRt = (x + 2).coerceAtMost(sw - 1)
                val pU = cur[yUp + x]
                val pD = cur[yDn + x]
                val pL = cur[rowOff + xLt]
                val pR = cur[rowOff + xRt]
                val nbR = (((pU shr 16) and 0xFF) + ((pD shr 16) and 0xFF) + ((pL shr 16) and 0xFF) + ((pR shr 16) and 0xFF)) / 4
                val nbG = (((pU shr 8) and 0xFF) + ((pD shr 8) and 0xFF) + ((pL shr 8) and 0xFF) + ((pR shr 8) and 0xFF)) / 4
                val nbB = ((pU and 0xFF) + (pD and 0xFF) + (pL and 0xFF) + (pR and 0xFF)) / 4
                val localContrast = abs(r - nbR) + abs(g - nbG) + abs(b - nbB)
                if (localContrast <= 24) continue

                val rc = ref[idx]
                val rr = (rc shr 16) and 0xFF
                val rg = (rc shr 8) and 0xFF
                val rb = rc and 0xFF
                val diff = abs(r - rr) + abs(g - rg) + abs(b - rb)
                if (diff > minDiff) {
                    scores[idx] = diff.toFloat()
                }
            }
        }

        // 3) Janela deslizante 5x5 para travar estritamente no pico do peixe (imune a ruídos distantes)
        val scaleX = rw.toFloat() / sw.toFloat()
        val scaleY = rh.toFloat() / sh.toFloat()

        val lastFishScaledX = lastFishPos?.let { (it.x - rect.left) / scaleX } ?: -1f
        val lastFishScaledY = lastFishPos?.let { (it.y - rect.top) / scaleY } ?: -1f
        val hasRecent = lastFishPos != null && (nowMs - lastFishTimeMs) < 900L

        var bestVal = 0f
        var bestGx = -1
        var bestGy = -1

        for (cy in 2 until sh - 2) {
            for (cx in 2 until sw - 2) {
                var sum = 0f
                for (dy in -2..2) {
                    val ro = (cy + dy) * sw
                    for (dx in -2..2) {
                        sum += scores[ro + (cx + dx)]
                    }
                }
                if (sum > 0f && hasRecent) {
                    val distPrev = hypot(cx - lastFishScaledX, cy - lastFishScaledY)
                    if (distPrev <= 14f) sum *= 1.18f
                }
                if (sum > bestVal) {
                    bestVal = sum
                    bestGx = cx
                    bestGy = cy
                }
            }
        }

        val detectedOk = bestVal >= 220f && bestGx >= 0

        // 4) Adaptação suave do fundo fora do peixe e fora do círculo branco
        //    (limpa qualquer fantasma do 1º frame em ~2-3 frames!)
        for (y in 0 until sh) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                if (circleCenterScaled != null) {
                    val dc = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    if (dc <= circleRadiusScaled + 3.5f) continue
                }
                if (detectedOk) {
                    val df = hypot((x - bestGx).toFloat(), (y - bestGy).toFloat())
                    if (df <= 6.5f) continue
                }
                val idx = rowOff + x
                val c = cur[idx]
                val rc = ref[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val rr = (rc shr 16) and 0xFF
                val rg = (rc shr 8) and 0xFF
                val rb = rc and 0xFF
                // Mistura 25% do frame atual para convergência rápida do cenário limpo
                val nr = (rr * 3 + r) / 4
                val ng = (rg * 3 + g) / 4
                val nb = (rb * 3 + b) / 4
                ref[idx] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
        }

        val circleScreen = circleCenterScaled?.let {
            PointF(rect.left + it.x * scaleX, rect.top + it.y * scaleY)
        }
        val radiusScreen = circleRadiusScaled * ((scaleX + scaleY) / 2f)

        // 5) Centroide ponderado 7x7 ao redor do pico detectado
        var rawFishScreen: PointF? = null
        if (detectedOk) {
            var wSum = 0f
            var wxSum = 0f
            var wySum = 0f
            val ya = (bestGy - 3).coerceAtLeast(0)
            val yb = (bestGy + 3).coerceAtMost(sh - 1)
            val xa = (bestGx - 3).coerceAtLeast(0)
            val xb = (bestGx + 3).coerceAtMost(sw - 1)
            for (yy in ya..yb) {
                val ro = yy * sw
                for (xx in xa..xb) {
                    val sc = scores[ro + xx]
                    if (sc > 0f) {
                        wSum += sc
                        wxSum += xx * sc
                        wySum += yy * sc
                    }
                }
            }
            if (wSum > 0f) {
                lostFrames = 0
                rawFishScreen = PointF(
                    rect.left + (wxSum / wSum) * scaleX,
                    rect.top + (wySum / wSum) * scaleY
                )
            } else {
                lostFrames++
            }
        } else {
            lostFrames++
        }

        // 6) Atualiza velocidade e faz predição curta (leadFactor)
        val dt = (nowMs - lastFishTimeMs).coerceAtLeast(1L)
        if (rawFishScreen != null) {
            if (lastFishPos != null && dt in 10L..600L) {
                val instVx = ((rawFishScreen.x - lastFishPos!!.x) / dt).coerceIn(-1.2f, 1.2f)
                val instVy = ((rawFishScreen.y - lastFishPos!!.y) / dt).coerceIn(-1.2f, 1.2f)
                velX = velX * 0.55f + instVx * 0.45f
                velY = velY * 0.55f + instVy * 0.45f
            }
            lastFishPos = rawFishScreen
            lastFishTimeMs = nowMs
        }

        // Se o peixe sumiu por 1-3 frames (atrás da isca), extrapola pela última direção
        val basePos: PointF? = rawFishScreen ?: if (lostFrames <= 3 && lastFishPos != null) {
            PointF(
                lastFishPos!!.x + velX * dt.coerceAtMost(120L),
                lastFishPos!!.y + velY * dt.coerceAtMost(120L)
            )
        } else {
            null
        }

        val predicted: PointF? = basePos?.let { p ->
            val leadMs = 85f * leadFactor
            PointF(
                (p.x + velX * leadMs).coerceIn(rect.left + 8f, rect.right - 8f),
                (p.y + velY * leadMs).coerceIn(rect.top + 8f, rect.bottom - 8f)
            )
        }

        // 7) Decisão de clique com zona morta (evita tremer quando o peixe já está no centro)
        if (predicted == null || circleScreen == null) {
            return TrackResult(
                fishPos = rawFishScreen,
                predictedPos = predicted,
                circleCenter = circleScreen,
                circleRadius = radiusScreen,
                shouldClick = predicted != null,
                clickTarget = predicted,
                distanceToCircle = Float.MAX_VALUE,
                holdMs = 30L,
                minDelayMs = 75L
            )
        }

        val dist = hypot(predicted.x - circleScreen.x, predicted.y - circleScreen.y)
        val deadzone = radiusScreen * deadzoneRatio
        val shouldClick = dist > deadzone

        return TrackResult(
            fishPos = rawFishScreen,
            predictedPos = predicted,
            circleCenter = circleScreen,
            circleRadius = radiusScreen,
            shouldClick = shouldClick,
            clickTarget = if (shouldClick) predicted else null,
            distanceToCircle = dist,
            holdMs = if (dist > radiusScreen * 1.2f) 40L else 28L,
            minDelayMs = 75L
        )
    }

    /**
     * Verifica se o minigame de pesca ainda está aberto olhando para o azul da água no aquário.
     */
    fun isFishingActive(frame: Bitmap): Boolean {
        val rect = getAquariumRect(frame.width, frame.height)
        val sampleY = (rect.top + rect.height() * 0.14f).toInt().coerceIn(0, frame.height - 1)
        var bluePixels = 0
        val step = max(1, rect.width() / 20)
        var total = 0
        for (x in rect.left until rect.right step step) {
            val c = frame.getPixel(x, sampleY)
            val r = Color.red(c)
            val g = Color.green(c)
            val b = Color.blue(c)
            if (b > 170 && g > 110 && r < 150) bluePixels++
            total++
        }
        return total > 0 && bluePixels.toFloat() / total.toFloat() >= 0.45f
    }
}
