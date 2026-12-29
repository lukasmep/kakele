package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Rastreador de Pesca (Kakele).
 * Peixe: cor cinza-ciano agrupada em blocos. Círculo: caixa que envolve os arcos brancos.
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

    // Grade quase na resolução original: em 96x56 o peixe virava 2-3 pixels e sumia
    private val sw = 332
    private val sh = 192
    private val totalCells = sw * sh

    private var lastCircleScaled: PointF? = null
    private var circleMissStreak: Int = 0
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

    // Corpo do peixe: cinza-ciano (G e B próximos). Água azul tem B muito maior que G.
    private fun isFishColor(r: Int, g: Int, b: Int): Boolean =
        r in 90..235 && g >= 150 && abs(b - g) <= 32 && g - r >= 15

    private fun isRingWhite(r: Int, g: Int, b: Int): Boolean =
        r > 220 && g > 220 && b > 220 && abs(b - r) <= 18

    private class Blob(
        val area: Int, val minX: Int, val maxX: Int, val minY: Int, val maxY: Int,
        val cx: Float, val cy: Float
    )

    /** Agrupa pixels vizinhos (8 direções). Consome o mask. */
    private fun findBlobs(mask: BooleanArray): List<Blob> {
        val blobs = ArrayList<Blob>()
        val stack = IntArray(totalCells)
        for (start in 0 until totalCells) {
            if (!mask[start]) continue
            mask[start] = false
            stack[0] = start
            var top = 1
            var area = 0
            var sumX = 0L
            var sumY = 0L
            var minX = sw
            var maxX = 0
            var minY = sh
            var maxY = 0
            while (top > 0) {
                val i = stack[--top]
                val x = i % sw
                val y = i / sw
                area++
                sumX += x
                sumY += y
                minX = min(minX, x)
                maxX = max(maxX, x)
                minY = min(minY, y)
                maxY = max(maxY, y)
                for (ny in max(0, y - 1)..min(sh - 1, y + 1)) {
                    for (nx in max(0, x - 1)..min(sw - 1, x + 1)) {
                        val n = ny * sw + nx
                        if (mask[n]) {
                            mask[n] = false
                            stack[top++] = n
                        }
                    }
                }
            }
            blobs.add(Blob(area, minX, maxX, minY, maxY, sumX.toFloat() / area, sumY.toFloat() / area))
        }
        return blobs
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

        val whiteMask = BooleanArray(totalCells)
        val fishMask = BooleanArray(totalCells)
        for (i in 0 until totalCells) {
            val c = cur[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            whiteMask[i] = isRingWhite(r, g, b)
            fishMask[i] = isFishColor(r, g, b)
        }

        // Os corais claros dos cantos inferiores são fixos e têm a mesma cor do peixe
        val floorY = sh * 0.90f
        val scaleX = rw.toFloat() / sw.toFloat()
        val scaleY = rh.toFloat() / sh.toFloat()

        // 1) Círculo: o anel é formado por 4 arcos; o centro é o da caixa que envolve todos
        val arcs = findBlobs(whiteMask).filter { it.area >= 6 && it.cy < floorY * 0.96f }
        var circleCenterScaled: PointF? = null
        var circleRadiusScaled = 24f
        if (arcs.isNotEmpty()) {
            val minX = arcs.minOf { it.minX }
            val maxX = arcs.maxOf { it.maxX } + 1
            val minY = arcs.minOf { it.minY }
            val maxY = arcs.maxOf { it.maxY } + 1
            val w = maxX - minX
            val h = maxY - minY
            val size = max(w, h)
            if (size in 18..88) {
                val radius = size / 2f
                // Anel cortado na borda de cima: calcula o centro a partir da parte de baixo
                val cy = when {
                    h >= w - 4 -> (minY + maxY) / 2f
                    minY < 10 -> maxY - radius
                    else -> minY + radius
                }
                circleCenterScaled = PointF((minX + maxX) / 2f, cy)
                circleRadiusScaled = radius
                lastCircleScaled = circleCenterScaled
                circleMissStreak = 0
            }
        }

        // 2) Peixe: maior grupo da cor dele, com preferência para perto da última posição
        val hasRecent = lastFishPos != null && (nowMs - lastFishTimeMs) < 900L
        val best = findBlobs(fishMask)
            .filter {
                it.area in 10..950 && it.maxX - it.minX < 68 && it.maxY - it.minY < 52 && it.cy < floorY
            }
            .maxByOrNull { blob ->
                var score = blob.area.toFloat()
                if (hasRecent) {
                    val px = (lastFishPos!!.x - clampedLeft) / scaleX
                    val py = (lastFishPos!!.y - clampedTop) / scaleY
                    if (hypot(blob.cx - px, blob.cy - py) <= 75f) score *= 2.2f
                }
                score
            }

        if (circleCenterScaled == null) {
            circleMissStreak++
            if (circleMissStreak <= 2 && lastCircleScaled != null) {
                circleCenterScaled = lastCircleScaled
            } else {
                lastCircleScaled = null
            }
        }
        val circleScreen = circleCenterScaled?.let {
            PointF(clampedLeft + it.x * scaleX, clampedTop + it.y * scaleY)
        }
        val radiusScreen = circleRadiusScaled * ((scaleX + scaleY) / 2f)

        val rawFishScreen: PointF? = best?.let {
            PointF(clampedLeft + it.cx * scaleX, clampedTop + it.cy * scaleY)
        }
        if (rawFishScreen != null) lostFrames = 0 else lostFrames++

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
            holdMs = if (dist > radiusScreen * 1.15f) 34L else 22L,
            minDelayMs = 45L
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
