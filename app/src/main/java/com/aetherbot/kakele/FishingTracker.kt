package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Rastreador de Pesca (Kakele) focado na assinatura real do peixe (ciano-gelo com contorno escuro)
 * + fallback leve por diferença de fundo.
 * - Não bloqueia mais o canto inferior direito (onde o peixe nasce/nada).
 * - Ignora água azul, anel branco, minhoca vermelha, areia, coral e algas verdes pela cor exata.
 */
class FishingTracker(
    var roiLeftFrac: Float = 0.292f,
    var roiTopFrac: Float = 0.300f,
    var roiRightFrac: Float = 0.708f,
    var roiBottomFrac: Float = 0.698f,
    var deadzoneRatio: Float = 0.28f,
    var leadFactor: Float = 0.35f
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

    // Grade maior (96x56) para o peixe não sumir no redimensionamento
    private val sw = 96
    private val sh = 56
    private val totalCells = sw * sh

    private var lastCircleScaled: PointF? = null
    private var lastFishPos: PointF? = null
    private var lastFishTimeMs: Long = 0L
    private var velX: Float = 0f
    private var velY: Float = 0f
    private var lostFrames: Int = 0

    fun reset() {
        lastCircleScaled = null
        resetMotionState()
    }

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

    private fun isFishCyan(r: Int, g: Int, b: Int): Boolean {
        // Corpo ciano-gelo do peixe (rejeita água azul, branco puro do anel, algas verdes e areia)
        return r in 140..232 &&
            g in 195..255 &&
            b in 210..255 &&
            (b - r) >= 12 &&
            (g - r) >= 10 &&
            abs(b - g) <= 38
    }

    private fun isFishDarkDetail(r: Int, g: Int, b: Int): Boolean {
        // Listras azul-acinzentadas e olho/contorno escuro do peixe
        return r < 115 && g < 145 && b < 175 && b >= r
    }

    fun processFrame(frame: Bitmap, nowMs: Long, customRect: Rect? = null): TrackResult {
        val rect = customRect ?: getAquariumRect(frame.width, frame.height)
        val clampedLeft = rect.left.coerceIn(0, frame.width - 1)
        val clampedTop = rect.top.coerceIn(0, frame.height - 1)
        val rw = rect.width().coerceAtLeast(1).coerceAtMost(frame.width - clampedLeft)
        val rh = rect.height().coerceAtLeast(1).coerceAtMost(frame.height - clampedTop)

        var crop: Bitmap? = null
        var scaled: Bitmap? = null
        val cur = IntArray(totalCells)
        try {
            crop = Bitmap.createBitmap(frame, clampedLeft, clampedTop, rw, rh)
            scaled = Bitmap.createScaledBitmap(crop, sw, sh, false)
            scaled.getPixels(cur, 0, sw, 0, 0, sw, sh)
        } finally {
            if (scaled != null && scaled !== crop) runCatching { scaled.recycle() }
            runCatching { crop?.recycle() }
        }

        // 1) Localiza o círculo branco por agrupamento de pixels brancos puros (R,G,B > 222 e baixa saturação)
        val gridCols = 12
        val gridRows = 7
        val density = IntArray(gridCols * gridRows)
        val isWhite = BooleanArray(totalCells)
        for (y in 0 until sh) {
            val rowOff = y * sw
            val gyBin = (y * gridRows / sh).coerceIn(0, gridRows - 1)
            for (x in 0 until sw) {
                val idx = rowOff + x
                val c = cur[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r > 220 && g > 220 && b > 220 && abs(b - r) <= 18) {
                    isWhite[idx] = true
                    density[gyBin * gridCols + (x * gridCols / sw).coerceIn(0, gridCols - 1)]++
                }
            }
        }

        var bestBinScore = 0
        var bestBinX = -1
        var bestBinY = -1
        for (by in 0 until gridRows) {
            for (bx in 0 until gridCols) {
                var sum = 0
                for (dy in -1..1) {
                    val ny = by + dy
                    if (ny !in 0 until gridRows) continue
                    for (dx in -1..1) {
                        val nx = bx + dx
                        if (nx !in 0 until gridCols) continue
                        sum += density[ny * gridCols + nx]
                    }
                }
                if (sum > bestBinScore) {
                    bestBinScore = sum
                    bestBinX = bx
                    bestBinY = by
                }
            }
        }

        val circleCenterScaled: PointF?
        val circleRadiusScaled: Float
        if (bestBinScore >= 6 && bestBinX >= 0) {
            val approxCx = ((bestBinX + 0.5f) * sw) / gridCols
            val approxCy = ((bestBinY + 0.5f) * sh) / gridRows
            val maxClusterDist = min(sw, sh) * 0.34f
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
                    if (!isWhite[rowOff + x]) continue
                    if (hypot(x - approxCx, y - approxCy) <= maxClusterDist) {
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
            if (whiteCount >= 6) {
                circleCenterScaled = PointF((whiteSumX / whiteCount).toFloat(), (whiteSumY / whiteCount).toFloat())
                circleRadiusScaled = (max(maxWX - minWX, maxWY - minWY) / 2f).coerceIn(6f, min(sw, sh) * 0.25f)
                lastCircleScaled = circleCenterScaled
            } else {
                circleCenterScaled = lastCircleScaled
                circleRadiusScaled = min(sw, sh) * 0.14f
            }
        } else {
            circleCenterScaled = lastCircleScaled
            circleRadiusScaled = min(sw, sh) * 0.14f
        }

        // 2) Mapa de pontuação direta do peixe (ciano-gelo com suporte de detalhes escuros ao redor)
        val cyanMask = BooleanArray(totalCells)
        val darkMask = BooleanArray(totalCells)
        for (y in 1 until sh - 1) {
            val rowOff = y * sw
            for (x in 1 until sw - 1) {
                val idx = rowOff + x
                if (isWhite[idx]) continue
                val c = cur[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                // Ignora o anel branco e a minhoca vermelha
                if (circleCenterScaled != null) {
                    val d = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    if (abs(d - circleRadiusScaled) <= 2.4f) continue
                    if (d <= circleRadiusScaled * 0.40f && r > b + 12) continue
                }

                // Ignora algas verdes em qualquer posição
                if (g > r + 15 && g > b + 12) continue

                if (isFishCyan(r, g, b)) {
                    cyanMask[idx] = true
                } else if (isFishDarkDetail(r, g, b)) {
                    darkMask[idx] = true
                }
            }
        }

        val scaleX = rw.toFloat() / sw.toFloat()
        val scaleY = rh.toFloat() / sh.toFloat()
        val lastFishScaledX = lastFishPos?.let { (it.x - clampedLeft) / scaleX } ?: -1f
        val lastFishScaledY = lastFishPos?.let { (it.y - clampedTop) / scaleY } ?: -1f
        val hasRecent = lastFishPos != null && (nowMs - lastFishTimeMs) < 900L

        // 3) Janela 7x5 (formato horizontal do peixe): exige bloco real de pixels ciano + detalhe escuro
        //    (bolhas soltas têm só 1-2 pixels e não passam do limite mínimo!)
        var bestScore = 0f
        var bestGx = -1
        var bestGy = -1

        for (cy in 3 until sh - 3) {
            for (cx in 4 until sw - 4) {
                var cyanCnt = 0
                var darkCnt = 0
                for (dy in -2..2) {
                    val ro = (cy + dy) * sw
                    for (dx in -3..3) {
                        val i = ro + (cx + dx)
                        if (cyanMask[i]) cyanCnt++
                        else if (darkMask[i]) darkCnt++
                    }
                }
                if (cyanCnt < 4) continue
                var score = cyanCnt * 10f + min(darkCnt, 12) * 2.5f
                if (hasRecent) {
                    val distPrev = hypot(cx - lastFishScaledX, cy - lastFishScaledY)
                    if (distPrev <= 20f) score *= 1.30f
                }
                if (score > bestScore) {
                    bestScore = score
                    bestGx = cx
                    bestGy = cy
                }
            }
        }

        val circleScreen = circleCenterScaled?.let {
            PointF(clampedLeft + it.x * scaleX, clampedTop + it.y * scaleY)
        }
        val radiusScreen = circleRadiusScaled * ((scaleX + scaleY) / 2f)

        var rawFishScreen: PointF? = null
        if (bestGx >= 0 && bestScore >= 45f) {
            var sumX = 0f
            var sumY = 0f
            var cnt = 0
            for (yy in (bestGy - 2).coerceAtLeast(0)..(bestGy + 2).coerceAtMost(sh - 1)) {
                val ro = yy * sw
                for (xx in (bestGx - 3).coerceAtLeast(0)..(bestGx + 3).coerceAtMost(sw - 1)) {
                    if (cyanMask[ro + xx]) {
                        sumX += xx
                        sumY += yy
                        cnt++
                    }
                }
            }
            if (cnt > 0) {
                lostFrames = 0
                rawFishScreen = PointF(
                    clampedLeft + (sumX / cnt) * scaleX,
                    clampedTop + (sumY / cnt) * scaleY
                )
            } else {
                lostFrames++
            }
        } else {
            lostFrames++
        }

        // 4) Velocidade + predição curta
        val dt = (nowMs - lastFishTimeMs).coerceAtLeast(1L)
        if (rawFishScreen != null) {
            if (lastFishPos != null && dt in 10L..600L) {
                velX = velX * 0.55f + ((rawFishScreen.x - lastFishPos!!.x) / dt).coerceIn(-1.2f, 1.2f) * 0.45f
                velY = velY * 0.55f + ((rawFishScreen.y - lastFishPos!!.y) / dt).coerceIn(-1.2f, 1.2f) * 0.45f
            }
            lastFishPos = rawFishScreen
            lastFishTimeMs = nowMs
        }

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
                (p.x + velX * leadMs).coerceIn(clampedLeft + 8f, clampedLeft + rw - 8f),
                (p.y + velY * leadMs).coerceIn(clampedTop + 8f, clampedTop + rh - 8f)
            )
        }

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
                minDelayMs = 70L
            )
        }

        val dist = hypot(predicted.x - circleScreen.x, predicted.y - circleScreen.y)
        val shouldClick = dist > radiusScreen * deadzoneRatio
        return TrackResult(
            fishPos = rawFishScreen,
            predictedPos = predicted,
            circleCenter = circleScreen,
            circleRadius = radiusScreen,
            shouldClick = shouldClick,
            clickTarget = if (shouldClick) predicted else null,
            distanceToCircle = dist,
            holdMs = if (dist > radiusScreen * 1.2f) 38L else 26L,
            minDelayMs = 70L
        )
    }

    fun isFishingActive(frame: Bitmap): Boolean {
        val rect = getAquariumRect(frame.width, frame.height)
        val sampleY = (rect.top + rect.height() * 0.14f).toInt().coerceIn(0, frame.height - 1)
        var bluePixels = 0
        var total = 0
        val step = max(1, rect.width() / 20)
        for (x in rect.left until rect.right step step) {
            val c = frame.getPixel(x, sampleY)
            if (Color.blue(c) > 170 && Color.green(c) > 110 && Color.red(c) < 150) bluePixels++
            total++
        }
        return total > 0 && bluePixels.toFloat() / total.toFloat() >= 0.45f
    }
}
