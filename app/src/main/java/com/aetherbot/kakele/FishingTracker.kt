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
 * Revisão anti-bolhas / anti-algas:
 * - Fundo persistente multi-slot (4 cores por célula) que aprende fases de animação das algas/bolhas
 * - Filtro de folhagem verde restrito às zonas inferiores laterais (preserva peixes na água aberta)
 * - Mapa automático de calor de animação (animHeat) para suprimir bolhas recorrentes
 * - Detecção do círculo branco por pico de densidade (evita distorção por bolhas claras)
 * - Trava de continuidade (evita pular do peixe em água aberta direto para os cantos de alga)
 * - ROI fallback recalibrada para o aquário ampliado (x: 0.292..0.708, y: 0.300..0.698)
 */
class FishingTracker(
    var roiLeftFrac: Float = 0.292f,
    var roiTopFrac: Float = 0.300f,
    var roiRightFrac: Float = 0.708f,
    var roiBottomFrac: Float = 0.698f,
    var diffThreshold: Int = 32,
    var deadzoneRatio: Float = 0.32f,
    var leadFactor: Float = 0.36f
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

    private val sw = 72
    private val sh = 44
    private val totalCells = sw * sh
    private val bgSlots = 4

    private var bgR: IntArray? = null
    private var bgG: IntArray? = null
    private var bgB: IntArray? = null
    private var bgHits: IntArray? = null
    private var bgCount: IntArray? = null
    private var animHeat: IntArray? = null
    private var prevCur: IntArray? = null
    private var framesSeen: Int = 0

    private var lastCircleScaled: PointF? = null
    private var lastFishPos: PointF? = null
    private var lastFishTimeMs: Long = 0L
    private var velX: Float = 0f
    private var velY: Float = 0f
    private var lostFrames: Int = 0

    fun reset() {
        bgR = null
        bgG = null
        bgB = null
        bgHits = null
        bgCount = null
        animHeat = null
        prevCur = null
        framesSeen = 0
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

    private fun isCornerAlgaeZone(gx: Int, gy: Int): Boolean {
        val lowerRight = gy >= (sh * 54) / 100 && gx >= (sw * 76) / 100
        val lowerLeft = gy >= (sh * 60) / 100 && gx <= (sw * 24) / 100
        val bottomLeftTuft = gy >= (sh * 78) / 100 && gx <= (sw * 34) / 100
        return lowerRight || lowerLeft || bottomLeftTuft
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
            if (scaled != null && scaled !== crop) {
                runCatching { scaled.recycle() }
            }
            runCatching { crop?.recycle() }
        }

        if (bgR == null || bgG == null || bgB == null || bgHits == null || bgCount == null || animHeat == null) {
            val rArr = IntArray(totalCells * bgSlots)
            val gArr = IntArray(totalCells * bgSlots)
            val bArr = IntArray(totalCells * bgSlots)
            val hArr = IntArray(totalCells * bgSlots)
            val cArr = IntArray(totalCells)
            for (i in 0 until totalCells) {
                val c = cur[i]
                val base = i * bgSlots
                rArr[base] = (c shr 16) and 0xFF
                gArr[base] = (c shr 8) and 0xFF
                bArr[base] = c and 0xFF
                hArr[base] = 1
                cArr[i] = 1
            }
            bgR = rArr; bgG = gArr; bgB = bArr; bgHits = hArr; bgCount = cArr
            animHeat = IntArray(totalCells)
            prevCur = cur.copyOf()
            framesSeen = 1
            return TrackResult(null, null, null, min(rw, rh) * 0.10f, false, null, Float.MAX_VALUE, 30L, 75L, true)
        }

        framesSeen++
        val rSlots = bgR!!; val gSlots = bgG!!; val bSlots = bgB!!
        val hitSlots = bgHits!!; val cntSlots = bgCount!!
        val heat = animHeat!!; val prev = prevCur

        val gridCols = 9; val gridRows = 6
        val density = IntArray(gridCols * gridRows)
        val isWhite = BooleanArray(totalCells)
        for (y in 0 until sh) {
            val rowOff = y * sw
            val gyBin = (y * gridRows / sh).coerceIn(0, gridRows - 1)
            for (x in 0 until sw) {
                val idx = rowOff + x
                val c = cur[idx]
                if (((c shr 16) and 0xFF) > 218 && ((c shr 8) and 0xFF) > 218 && (c and 0xFF) > 218) {
                    isWhite[idx] = true
                    density[gyBin * gridCols + (x * gridCols / sw).coerceIn(0, gridCols - 1)]++
                }
            }
        }

        var bestBinScore = 0; var bestBinX = -1; var bestBinY = -1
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
                if (sum > bestBinScore) { bestBinScore = sum; bestBinX = bx; bestBinY = by }
            }
        }

        val circleCenterScaled: PointF?
        val circleRadiusScaled: Float
        if (bestBinScore >= 6 && bestBinX >= 0) {
            val approxCx = ((bestBinX + 0.5f) * sw) / gridCols
            val approxCy = ((bestBinY + 0.5f) * sh) / gridRows
            val maxClusterDist = min(sw, sh) * 0.34f
            var whiteSumX = 0.0; var whiteSumY = 0.0; var whiteCount = 0
            var minWX = sw; var maxWX = 0; var minWY = sh; var maxWY = 0
            for (y in 0 until sh) {
                val rowOff = y * sw
                for (x in 0 until sw) {
                    if (!isWhite[rowOff + x]) continue
                    if (hypot(x - approxCx, y - approxCy) <= maxClusterDist) {
                        whiteSumX += x; whiteSumY += y; whiteCount++
                        if (x < minWX) minWX = x; if (x > maxWX) maxWX = x
                        if (y < minWY) minWY = y; if (y > maxWY) maxWY = y
                    }
                }
            }
            if (whiteCount >= 6) {
                circleCenterScaled = PointF((whiteSumX / whiteCount).toFloat(), (whiteSumY / whiteCount).toFloat())
                circleRadiusScaled = (max(maxWX - minWX, maxWY - minWY) / 2f).coerceIn(5f, min(sw, sh) * 0.25f)
                lastCircleScaled = circleCenterScaled
            } else {
                circleCenterScaled = lastCircleScaled; circleRadiusScaled = min(sw, sh) * 0.14f
            }
        } else {
            circleCenterScaled = lastCircleScaled; circleRadiusScaled = min(sw, sh) * 0.14f
        }

        val scaleX = rw.toFloat() / sw.toFloat()
        val scaleY = rh.toFloat() / sh.toFloat()
        val lastFishScaledX = lastFishPos?.let { (it.x - clampedLeft) / scaleX } ?: -1f
        val lastFishScaledY = lastFishPos?.let { (it.y - clampedTop) / scaleY } ?: -1f
        val hasRecent = lastFishPos != null && (nowMs - lastFishTimeMs) < 900L

        if (prev != null) {
            for (y in 0 until sh) {
                val rowOff = y * sw
                for (x in 0 until sw) {
                    val idx = rowOff + x
                    if (circleCenterScaled != null && hypot(x - circleCenterScaled.x, y - circleCenterScaled.y) <= circleRadiusScaled + 2.5f && !isCornerAlgaeZone(x, y)) continue
                    if (hasRecent && hypot(x - lastFishScaledX, y - lastFishScaledY) <= 10f) continue
                    val c = cur[idx]; val pc = prev[idx]
                    val dFrame = abs(((c shr 16) and 0xFF) - ((pc shr 16) and 0xFF)) +
                        abs(((c shr 8) and 0xFF) - ((pc shr 8) and 0xFF)) +
                        abs((c and 0xFF) - (pc and 0xFF))
                    if (dFrame > 46 && heat[idx] < 24) heat[idx]++
                }
            }
        }

        val scores = FloatArray(totalCells)
        val minDiff = diffThreshold * 2
        val minHitsReq = if (framesSeen >= 6) 2 else 1

        for (y in 1 until sh - 1) {
            val rowOff = y * sw
            val yUp = (y - 2).coerceAtLeast(0) * sw
            val yDn = (y + 2).coerceAtMost(sh - 1) * sw
            for (x in 1 until sw - 1) {
                val idx = rowOff + x
                val c = cur[idx]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                if (r > 215 && g > 215 && b > 215) continue
                val inCorner = isCornerAlgaeZone(x, y)
                if (inCorner && g >= r + 10 && g >= b + 4) continue
                if (circleCenterScaled != null) {
                    val d = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    if (abs(d - circleRadiusScaled) <= 2.6f) continue
                    if (d <= circleRadiusScaled * 0.44f && (r > b + 10 || (r < 80 && g < 80 && b < 90))) continue
                }
                val cellHeat = heat[idx]
                if ((inCorner && cellHeat >= 3) || cellHeat >= 5) continue

                val xLt = (x - 2).coerceAtLeast(0); val xRt = (x + 2).coerceAtMost(sw - 1)
                val pU = cur[yUp + x]; val pD = cur[yDn + x]; val pL = cur[rowOff + xLt]; val pR = cur[rowOff + xRt]
                val nbR = (((pU shr 16) and 0xFF) + ((pD shr 16) and 0xFF) + ((pL shr 16) and 0xFF) + ((pR shr 16) and 0xFF)) / 4
                val nbG = (((pU shr 8) and 0xFF) + ((pD shr 8) and 0xFF) + ((pL shr 8) and 0xFF) + ((pR shr 8) and 0xFF)) / 4
                val nbB = ((pU and 0xFF) + (pD and 0xFF) + (pL and 0xFF) + (pR and 0xFF)) / 4
                if (abs(r - nbR) + abs(g - nbG) + abs(b - nbB) <= 22) continue

                val ns = cntSlots[idx]; val base = idx * bgSlots
                var minSlotDiff = 9999; var hasRef = false
                for (s in 0 until ns) {
                    if (hitSlots[base + s] < minHitsReq) continue
                    hasRef = true
                    val d = abs(r - rSlots[base + s]) + abs(g - gSlots[base + s]) + abs(b - bSlots[base + s])
                    if (d < minSlotDiff) minSlotDiff = d
                }
                if (hasRef && minSlotDiff > minDiff) {
                    var sc = minSlotDiff.toFloat()
                    if (inCorner) sc *= 0.22f else if (cellHeat >= 2) sc *= 0.45f
                    scores[idx] = sc
                }
            }
        }

        var bestNearVal = 0f; var bestNearGx = -1; var bestNearGy = -1
        var bestOpenVal = 0f; var bestOpenGx = -1; var bestOpenGy = -1
        var bestAnyVal = 0f; var bestAnyGx = -1; var bestAnyGy = -1
        for (cy in 2 until sh - 2) {
            for (cx in 2 until sw - 2) {
                var sum = 0f
                for (dy in -2..2) {
                    val ro = (cy + dy) * sw
                    for (dx in -2..2) sum += scores[ro + (cx + dx)]
                }
                if (sum <= 0f) continue
                val inCorner = isCornerAlgaeZone(cx, cy)
                if (hasRecent && hypot(cx - lastFishScaledX, cy - lastFishScaledY) <= 18f) {
                    val boosted = sum * 1.45f
                    if (boosted > bestNearVal) { bestNearVal = boosted; bestNearGx = cx; bestNearGy = cy }
                }
                if (!inCorner && sum > bestOpenVal) { bestOpenVal = sum; bestOpenGx = cx; bestOpenGy = cy }
                if (sum > bestAnyVal) { bestAnyVal = sum; bestAnyGx = cx; bestAnyGy = cy }
            }
        }

        val minDet = 200f
        val bestGx: Int; val bestGy: Int; val detectedOk: Boolean
        when {
            hasRecent && bestNearVal >= minDet * 1.15f && !isCornerAlgaeZone(bestNearGx, bestNearGy) -> {
                bestGx = bestNearGx; bestGy = bestNearGy; detectedOk = true
            }
            bestOpenVal >= minDet -> { bestGx = bestOpenGx; bestGy = bestOpenGy; detectedOk = true }
            hasRecent && bestNearVal >= minDet * 1.25f -> { bestGx = bestNearGx; bestGy = bestNearGy; detectedOk = true }
            (!hasRecent || lostFrames >= 3) && bestAnyVal >= minDet * 1.65f -> {
                bestGx = bestAnyGx; bestGy = bestAnyGy; detectedOk = true
            }
            else -> { bestGx = -1; bestGy = -1; detectedOk = false }
        }

        for (y in 0 until sh) {
            val rowOff = y * sw
            for (x in 0 until sw) {
                val inCorner = isCornerAlgaeZone(x, y)
                if (circleCenterScaled != null) {
                    val dc = hypot(x - circleCenterScaled.x, y - circleCenterScaled.y)
                    if (inCorner) {
                        val cCheck = cur[rowOff + x]
                        val rC = (cCheck shr 16) and 0xFF; val gC = (cCheck shr 8) and 0xFF; val bC = cCheck and 0xFF
                        if ((dc <= circleRadiusScaled + 2.6f && rC > 205 && gC > 205 && bC > 205) || (dc <= circleRadiusScaled * 0.44f && rC > bC + 10)) continue
                    } else if (dc <= circleRadiusScaled + 3.0f) continue
                }
                if (detectedOk && !inCorner && hypot((x - bestGx).toFloat(), (y - bestGy).toFloat()) <= 6.5f) continue
                val idx = rowOff + x; val c = cur[idx]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                val ns = cntSlots[idx]; val base = idx * bgSlots
                var matched = -1
                for (s in 0 until ns) {
                    if (abs(r - rSlots[base + s]) + abs(g - gSlots[base + s]) + abs(b - bSlots[base + s]) <= 34) {
                        matched = s; break
                    }
                }
                if (matched >= 0) {
                    if (hitSlots[base + matched] < 200) hitSlots[base + matched]++
                } else if (ns < bgSlots) {
                    rSlots[base + ns] = r; gSlots[base + ns] = g; bSlots[base + ns] = b
                    hitSlots[base + ns] = 1; cntSlots[idx] = ns + 1
                } else {
                    var minS = 0; var minH = hitSlots[base]
                    for (s in 1 until bgSlots) if (hitSlots[base + s] < minH) { minH = hitSlots[base + s]; minS = s }
                    if (minH <= 2) { rSlots[base + minS] = r; gSlots[base + minS] = g; bSlots[base + minS] = b; hitSlots[base + minS] = 1 }
                }
            }
        }
        prevCur = cur

        val circleScreen = circleCenterScaled?.let { PointF(clampedLeft + it.x * scaleX, clampedTop + it.y * scaleY) }
        val radiusScreen = circleRadiusScaled * ((scaleX + scaleY) / 2f)

        var rawFishScreen: PointF? = null
        if (detectedOk) {
            var wSum = 0f; var wxSum = 0f; var wySum = 0f
            for (yy in (bestGy - 3).coerceAtLeast(0)..(bestGy + 3).coerceAtMost(sh - 1)) {
                val ro = yy * sw
                for (xx in (bestGx - 3).coerceAtLeast(0)..(bestGx + 3).coerceAtMost(sw - 1)) {
                    val sc = scores[ro + xx]
                    if (sc > 0f) { wSum += sc; wxSum += xx * sc; wySum += yy * sc }
                }
            }
            if (wSum > 0f) {
                lostFrames = 0
                rawFishScreen = PointF(clampedLeft + (wxSum / wSum) * scaleX, clampedTop + (wySum / wSum) * scaleY)
            } else lostFrames++
        } else lostFrames++

        val dt = (nowMs - lastFishTimeMs).coerceAtLeast(1L)
        if (rawFishScreen != null) {
            if (lastFishPos != null && dt in 10L..600L) {
                velX = velX * 0.55f + ((rawFishScreen.x - lastFishPos!!.x) / dt).coerceIn(-1.2f, 1.2f) * 0.45f
                velY = velY * 0.55f + ((rawFishScreen.y - lastFishPos!!.y) / dt).coerceIn(-1.2f, 1.2f) * 0.45f
            }
            lastFishPos = rawFishScreen; lastFishTimeMs = nowMs
        }

        val basePos: PointF? = rawFishScreen ?: if (lostFrames <= 3 && lastFishPos != null) {
            PointF(lastFishPos!!.x + velX * dt.coerceAtMost(120L), lastFishPos!!.y + velY * dt.coerceAtMost(120L))
        } else null

        val predicted: PointF? = basePos?.let { p ->
            val leadMs = 85f * leadFactor
            PointF(
                (p.x + velX * leadMs).coerceIn(clampedLeft + 8f, clampedLeft + rw - 8f),
                (p.y + velY * leadMs).coerceIn(clampedTop + 8f, clampedTop + rh - 8f)
            )
        }

        if (predicted == null || circleScreen == null) {
            return TrackResult(rawFishScreen, predicted, circleScreen, radiusScreen, predicted != null, predicted, Float.MAX_VALUE, 30L, 75L)
        }

        val dist = hypot(predicted.x - circleScreen.x, predicted.y - circleScreen.y)
        val shouldClick = dist > radiusScreen * deadzoneRatio
        return TrackResult(
            rawFishScreen, predicted, circleScreen, radiusScreen, shouldClick,
            if (shouldClick) predicted else null, dist,
            if (dist > radiusScreen * 1.2f) 40L else 28L, 75L
        )
    }

    fun isFishingActive(frame: Bitmap): Boolean {
        val rect = getAquariumRect(frame.width, frame.height)
        val sampleY = (rect.top + rect.height() * 0.14f).toInt().coerceIn(0, frame.height - 1)
        var bluePixels = 0; var total = 0
        val step = max(1, rect.width() / 20)
        for (x in rect.left until rect.right step step) {
            val c = frame.getPixel(x, sampleY)
            if (Color.blue(c) > 170 && Color.green(c) > 110 && Color.red(c) < 150) bluePixels++
            total++
        }
        return total > 0 && bluePixels.toFloat() / total.toFloat() >= 0.45f
    }
}
