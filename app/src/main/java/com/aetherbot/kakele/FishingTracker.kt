package com.kakelebot.fishing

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
 * Calibrado a partir do vídeo com aquário ampliado:
 * - Tudo no cenário (areia, algas, baú, coral vermelho e silhuetas escuras de fundo) é 100% estático.
 * - Apenas o PEIXE (alvo real) e o CÍRCULO BRANCO (com a isca vermelha) se movem.
 * - Usa diferença contra um Fundo de Referência (background subtraction) + máscara do anel branco
 *   e da isca vermelha + predição curta de velocidade (vx, vy) para acompanhar sem perder o peixe.
 */
class FishingTracker(
    // ROI normalizada do aquário ampliado (evita o botão X vermelho e a barra inferior)
    var roiLeftFrac: Float = 0.295f,
    var roiTopFrac: Float = 0.205f,
    var roiRightFrac: Float = 0.705f,
    var roiBottomFrac: Float = 0.735f,
    // Tolerância de diferença de cor para considerar um pixel como "em movimento"
    var diffThreshold: Int = 36,
    // Zona morta em relação ao raio do círculo branco (evita tremedeira quando o peixe já está no centro)
    var deadzoneRatio: Float = 0.35f,
    // Fator de antecipação da velocidade (0.0 = sem predição, 0.4 = clica um pouco à frente do peixe)
    var leadFactor: Float = 0.40f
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
        val minDelayMs: Long
    )

    private var refPixels: IntArray? = null
    private var refW: Int = 0
    private var refH: Int = 0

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
        lastFishPos = null
        lastFishTimeMs = 0L
        velX = 0f
        velY = 0f
        lostFrames = 0
    }

    /**
     * Calcula o retângulo em pixels do aquário para a resolução atual da tela.
     */
    fun getAquariumRect(screenW: Int, screenH: Int): Rect {
        val left = (screenW * roiLeftFrac).toInt().coerceIn(0, screenW - 1)
        val top = (screenH * roiTopFrac).toInt().coerceIn(0, screenH - 1)
        val right = (screenW * roiRightFrac).toInt().coerceIn(left + 1, screenW)
        val bottom = (screenH * roiBottomFrac).toInt().coerceIn(top + 1, screenH)
        return Rect(left, top, right, bottom)
    }

    /**
     * Salva um frame do aquário como fundo de referência limpo (estático).
     * Ideal chamar logo ao abrir o minigame ou após atualizar o frame.
     */
    fun captureReferenceBackground(frame: Bitmap) {
        val rect = getAquariumRect(frame.width, frame.height)
        val rw = rect.width()
        val rh = rect.height()
        // Reduz resolução em 2x para performance (~5-10 ms por frame no Android)
        val sw = max(1, rw / 2)
        val sh = max(1, rh / 2)
        val scaled = Bitmap.createScaledBitmap(
            Bitmap.createBitmap(frame, rect.left, rect.top, rw, rh),
            sw, sh, false
        )
        val buf = IntArray(sw * sh)
        scaled.getPixels(buf, 0, sw, 0, 0, sw, sh)
        refPixels = buf
        refW = sw
        refH = sh
    }

    /**
     * Processa o frame atual do jogo e retorna onde clicar (ou null se o peixe já estiver no centro).
     */
    fun processFrame(frame: Bitmap, nowMs: Long): TrackResult {
        val rect = getAquariumRect(frame.width, frame.height)
        val rw = rect.width()
        val rh = rect.height()
        val sw = max(1, rw / 2)
        val sh = max(1, rh / 2)

        val crop = Bitmap.createBitmap(frame, rect.left, rect.top, rw, rh)
        val scaled = Bitmap.createScaledBitmap(crop, sw, sh, false)
        val cur = IntArray(sw * sh)
        scaled.getPixels(cur, 0, sw, 0, 0, sw, sh)

        // Se ainda não temos fundo de referência, inicializa com o primeiro frame
        if (refPixels == null || refW != sw || refH != sh) {
            refPixels = cur.copyOf()
            refW = sw
            refH = sh
        }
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
                if (r > 230 && g > 230 && b > 230) {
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
        if (whiteCount >= 18) {
            val cx = (whiteSumX / whiteCount).toFloat()
            val cy = (whiteSumY / whiteCount).toFloat()
            val estRadius = max(maxWX - minWX, maxWY - minWY) / 2f
            circleCenterScaled = PointF(cx, cy)
            circleRadiusScaled = estRadius.coerceIn(10f, min(sw, sh) * 0.25f)
        } else {
            circleCenterScaled = null
            circleRadiusScaled = min(sw, sh) * 0.09f
        }

        // 2) Encontra o PEIXE via diferença contra o fundo estático,
        //    mascarando APENAS o anel branco e a isca vermelha no miolo do círculo.
        var fishSumX = 0.0
        var fishSumY = 0.0
        var fishCount = 0

        for (y in 0 until sh) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                val c = cur[rowOff + x]
                val rc = ref[rowOff + x]

                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                // Ignora pixels brancos puros do anel
                if (r > 225 && g > 225 && b > 225) continue

                // Se estiver dentro do círculo branco, ignora o anel e a isca vermelha central
                if (circleCenterScaled != null) {
                    val d = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    val onRing = abs(d - circleRadiusScaled) <= 4f
                    val onWorm = d <= circleRadiusScaled * 0.35f && r > 150 && g < 110 && b < 110
                    if (onRing || onWorm) continue
                }

                val rr = (rc shr 16) and 0xFF
                val rg = (rc shr 8) and 0xFF
                val rb = rc and 0xFF

                val diff = abs(r - rr) + abs(g - rg) + abs(b - rb)
                if (diff > diffThreshold * 2) {
                    fishSumX += x
                    fishSumY += y
                    fishCount++
                }
            }
        }

        // Converte coordenadas de volta para a tela real
        val scaleX = rw.toFloat() / sw.toFloat()
        val scaleY = rh.toFloat() / sh.toFloat()

        val circleScreen = circleCenterScaled?.let {
            PointF(rect.left + it.x * scaleX, rect.top + it.y * scaleY)
        }
        val radiusScreen = circleRadiusScaled * ((scaleX + scaleY) / 2f)

        val rawFishScreen: PointF? = if (fishCount >= 12) {
            lostFrames = 0
            PointF(
                rect.left + (fishSumX / fishCount).toFloat() * scaleX,
                rect.top + (fishSumY / fishCount).toFloat() * scaleY
            )
        } else {
            lostFrames++
            null
        }

        // 3) Atualiza velocidade e faz predição curta (leadFactor)
        val dt = (nowMs - lastFishTimeMs).coerceAtLeast(1L)
        if (rawFishScreen != null) {
            if (lastFishPos != null && dt in 10L..600L) {
                val instVx = (rawFishScreen.x - lastFishPos!!.x) / dt
                val instVy = (rawFishScreen.y - lastFishPos!!.y) / dt
                // Suavização exponencial para evitar saltos por ruído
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
            val leadMs = 80f * leadFactor
            PointF(
                (p.x + velX * leadMs).coerceIn(rect.left + 8f, rect.right - 8f),
                (p.y + velY * leadMs).coerceIn(rect.top + 8f, rect.bottom - 8f)
            )
        }

        // 4) Decisão de clique com zona morta (evita tremer quando o peixe já está no centro)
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
                minDelayMs = 80L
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
     * Verifica se o minigame de pesca ainda está aberto olhando para a barra/título do aquário.
     */
    fun isFishingActive(frame: Bitmap): Boolean {
        val rect = getAquariumRect(frame.width, frame.height)
        val sampleY = (rect.top + rect.height() * 0.12f).toInt().coerceIn(0, frame.height - 1)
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
