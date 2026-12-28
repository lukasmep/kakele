package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PointF
import kotlin.math.abs
import kotlin.math.hypot

/**
 * v142 (Fase 2 - Modularização): Módulo dedicado de Visão Computacional.
 * Centraliza classificadores de cor, leitura de barras HP/MP, detecção de mira vermelha,
 * obstáculos (cerca/água/parede), modal de opções, banner de aviso e bonequinho de perseguir.
 */
class VisionModule {

    private var purpleBotPeakLum: Float = 0f
    private var purplePeakAnchorX: Float = -1f
    private var purplePeakAnchorY: Float = -1f

    fun readBarPercent(frame: Bitmap, isHp: Boolean): Int {
        val w = frame.width
        val h = frame.height

        val xStart = (w * 0.112f).toInt().coerceIn(0, w - 1)
        val xEnd = (w * 0.264f).toInt().coerceIn(xStart + 10, w - 1)
        val yStart = (h * if (isHp) 0.010f else 0.056f).toInt().coerceIn(0, h - 1)
        val yEnd = (h * if (isHp) 0.052f else 0.102f).toInt().coerceIn(yStart + 2, h - 1)

        var bestRowY = -1
        var bestRowScore = 0
        var bestEmptyRowY = -1
        var bestEmptyCount = 0

        for (y in yStart..yEnd step 2) {
            var filled = 0
            var emptyDark = 0
            var totalSamples = 0
            for (x in xStart..xEnd step 4) {
                val p = frame.getPixel(x, y)
                totalSamples++
                if (isHp && isHpBarFilled(p)) filled++
                else if (!isHp && isMpBarBlue(p)) filled++
                else if (isBarEmptyDark(p)) emptyDark++
            }
            val score = filled * 2 + emptyDark
            if (filled >= 3 && score > bestRowScore) {
                bestRowScore = score
                bestRowY = y
            }
            if (totalSamples >= 10 && emptyDark >= (totalSamples * 0.45f).toInt() && emptyDark > bestEmptyCount) {
                bestEmptyCount = emptyDark
                bestEmptyRowY = y
            }
        }

        if (bestRowY == -1) {
            return if (bestEmptyRowY != -1) 1 else -1
        }

        var barLeft = -1
        var barRight = -1
        var lastFilledX = -1

        for (x in xStart..xEnd step 2) {
            val p = frame.getPixel(x, bestRowY)
            val isFilled = if (isHp) isHpBarFilled(p) else isMpBarBlue(p)
            val isEmpty = isBarEmptyDark(p)
            if (isFilled || isEmpty) {
                if (barLeft == -1) barLeft = x
                barRight = x
                if (isFilled) lastFilledX = x
            }
        }

        val totalWidth = barRight - barLeft
        if (barLeft == -1 || totalWidth < (w * 0.05f).toInt()) return -1
        if (lastFilledX <= barLeft) return 1

        val pct = (((lastFilledX - barLeft).toFloat() / totalWidth.toFloat()) * 100f).toInt()
        return pct.coerceIn(1, 100)
    }

    fun isPurpleSpellReady(frame: Bitmap, pt: PointF): Boolean {
        val w = frame.width
        val h = frame.height
        if (w < 200 || h < 200) return false

        if (purplePeakAnchorX < 0f || abs(pt.x - purplePeakAnchorX) > 25f || abs(pt.y - purplePeakAnchorY) > 25f) {
            purpleBotPeakLum = 0f
            purplePeakAnchorX = pt.x
            purplePeakAnchorY = pt.y
        }

        val baseCx = pt.x.toInt().coerceIn(0, w - 1)
        val baseCy = pt.y.toInt().coerceIn(0, h - 1)
        val findRad = (h * 0.045f).toInt().coerceIn(12, 42)
        val findStep = (h / 240).coerceIn(2, 5)

        var pSumX = 0L
        var pSumY = 0L
        var pHits = 0
        var pTotal = 0
        var sy = (baseCy - findRad).coerceAtLeast(0)
        val syEnd = (baseCy + findRad).coerceAtMost(h - 1)
        val sxStart = (baseCx - findRad).coerceAtLeast(0)
        val sxEnd = (baseCx + findRad).coerceAtMost(w - 1)
        while (sy <= syEnd) {
            var sx = sxStart
            while (sx <= sxEnd) {
                val p = frame.getPixel(sx, sy)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r >= 75 && b >= 95 && (b - g) >= 22 && (r - g) >= 15) {
                    pSumX += sx
                    pSumY += sy
                    pHits++
                }
                pTotal++
                sx += findStep
            }
            sy += findStep
        }
        if (pTotal == 0 || (pHits.toFloat() / pTotal.toFloat()) < 0.04f) return false

        val cx = if (pHits >= 6) (pSumX / pHits).toInt().coerceIn(0, w - 1) else baseCx
        val cy = if (pHits >= 6) (pSumY / pHits).toInt().coerceIn(0, h - 1) else baseCy

        val radX = (h * 0.036f).toInt().coerceIn(8, 30)
        val radY = (h * 0.044f).toInt().coerceIn(10, 38)
        val step = (h / 260).coerceIn(2, 4)

        fun avgLum(y0: Int, y1: Int): Float {
            val ya = y0.coerceIn(0, h - 1)
            val yb = y1.coerceIn(ya, h - 1)
            val xa = (cx - radX).coerceAtLeast(0)
            val xb = (cx + radX).coerceAtMost(w - 1)
            var sum = 0L
            var cnt = 0
            var yy = ya
            while (yy <= yb) {
                var xx = xa
                while (xx <= xb) {
                    val p = frame.getPixel(xx, yy)
                    sum += (Color.red(p) + Color.green(p) + Color.blue(p))
                    cnt += 3
                    xx += step
                }
                yy += step
            }
            return if (cnt > 0) sum.toFloat() / cnt.toFloat() else 0f
        }

        val topLum = avgLum(cy - radY, cy - (radY * 0.15f).toInt())
        val botLum = avgLum(cy + (radY * 0.30f).toInt(), cy + radY)
        val clearByRatio = topLum <= 1f || botLum >= topLum * 0.955f
        return botLum >= 70f && clearByRatio
    }

    fun isKakeleOptionsModalOpen(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val x0 = (w * 0.42f).toInt()
        val x1 = (w * 0.58f).toInt()
        val y0 = (h * 0.34f).toInt()
        val y1 = (h * 0.54f).toInt()
        val sx = (w / 140).coerceAtLeast(4)
        val sy = (h / 120).coerceAtLeast(3)
        var modalBlue = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (b >= 175 && g in 85..155 && r <= 55 && (b - r) >= 130) modalBlue++
                total++
                x += sx
            }
            y += sy
        }
        return total > 20 && modalBlue >= (total * 0.24f).toInt()
    }

    fun hasUnreachableToast(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 300 || h < 200) return false
        val x0 = (w * 0.42f).toInt()
        val x1 = (w * 0.58f).toInt()
        val y0 = (h * 0.895f).toInt()
        val y1 = (h * 0.945f).toInt()
        val stepX = (w / 180).coerceAtLeast(3)
        val stepY = (h / 160).coerceAtLeast(2)
        var darkBg = 0
        var whiteTxt = 0
        var total = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                if (r <= 48 && g <= 48 && b <= 54) darkBg++
                else if (r >= 210 && g >= 210 && b >= 210 && abs(r - b) <= 20) whiteTxt++
                total++
                x += stepX
            }
            y += stepY
        }
        return total > 20 && darkBg >= (total * 0.42f).toInt() && whiteTxt >= 4
    }

    fun detectChaseButtonState(bitmap: Bitmap, chaseButton: PointF): BestiaryEngine.ChaseState {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 300 || h < 200) return BestiaryEngine.ChaseState.HIDDEN

        val validChaseCal = chaseButton.x >= w * 0.70f && chaseButton.y >= h * 0.70f
        val cx = if (validChaseCal) chaseButton.x.toInt() else (w * 0.916f).toInt()
        val cy = if (validChaseCal) chaseButton.y.toInt() else (h * 0.935f).toInt()
        val rx = (w * 0.024f).toInt().coerceAtLeast(12)
        val ry = (h * 0.052f).toInt().coerceAtLeast(12)

        val minX = (cx - rx).coerceIn(0, w - 1)
        val maxX = (cx + rx).coerceIn(0, w - 1)
        val minY = (cy - ry).coerceIn(0, h - 1)
        val maxY = (cy + ry).coerceIn(0, h - 1)

        val step = ((rx * 2) / 24).coerceIn(2, 5)
        var redHits = 0
        var blueHits = 0
        var grayHits = 0
        var darkOutlineHits = 0
        var total = 0

        var y = minY
        while (y <= maxY) {
            var x = minX
            while (x <= maxX) {
                val p = bitmap.getPixel(x, y)
                val r = Color.red(p)
                val g = Color.green(p)
                val b = Color.blue(p)
                total++
                if (r <= 40 && g <= 40 && b <= 40) {
                    darkOutlineHits++
                } else if (r >= 120 && (r - g) >= 35 && (r - b) >= 35) {
                    redHits++
                } else if (b >= 130 && (b - r) >= 40 && (b - g) >= 15) {
                    blueHits++
                } else if (r in 75..195 && g in 75..195 && b in 75..195 &&
                    abs(r - g) <= 20 && abs(g - b) <= 20
                ) {
                    grayHits++
                }
                x += step
            }
            y += step
        }

        if (total < 20) return BestiaryEngine.ChaseState.HIDDEN
        val redRatio = redHits.toFloat() / total.toFloat()
        val blueRatio = blueHits.toFloat() / total.toFloat()
        val grayRatio = grayHits.toFloat() / total.toFloat()
        val darkRatio = darkOutlineHits.toFloat() / total.toFloat()

        if (darkRatio < 0.04f) return BestiaryEngine.ChaseState.HIDDEN
        return when {
            redRatio >= 0.08f && redHits > blueHits -> BestiaryEngine.ChaseState.RED
            blueRatio in 0.08f..0.55f && blueHits > redHits -> BestiaryEngine.ChaseState.BLUE
            grayRatio >= 0.08f -> BestiaryEngine.ChaseState.GRAY
            else -> BestiaryEngine.ChaseState.HIDDEN
        }
    }

    fun hasFenceBetween(
        bitmap: Bitmap,
        x1: Float,
        y1: Float,
        x2: Float,
        y2: Float,
        tileSize: Float
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val dx = x2 - x1
        val dy = y2 - y1
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        if (dist < tileSize * 1.15f) return false

        val startDist = tileSize * 0.75f
        val endDist = dist - tileSize * 0.60f
        if (endDist <= startDist) return false

        val perpX = -dy / dist
        val perpY = dx / dist
        val laneOffsets = floatArrayOf(-16f, 0f, 16f)

        val steps = ((endDist - startDist) / 8f).toInt().coerceAtLeast(4)
        var fenceHits = 0
        var waterHits = 0
        var wallHits = 0
        for (i in 0..steps) {
            val d = startDist + (endDist - startDist) * (i.toFloat() / steps)
            val bx = x1 + (dx / dist) * d
            val by = y1 + (dy / dist) * d
            var flatLightWallInSlice = 0
            for (off in laneOffsets) {
                val sx = (bx + perpX * off).toInt().coerceIn(0, w - 1)
                val sy = (by + perpY * off).toInt().coerceIn(0, h - 1)
                val p = bitmap.getPixel(sx, sy)
                if (isWoodenFence(p)) {
                    fenceHits++
                    if (fenceHits >= 6) return true
                } else if (isWater(p) || isPureVoidBlack(p)) {
                    waterHits++
                    if (waterHits >= 5) return true
                } else {
                    val r = Color.red(p)
                    val g = Color.green(p)
                    val b = Color.blue(p)
                    if (r in 152..198 && g in 152..198 && b in 152..204 &&
                        abs(r - g) <= 10 && abs(g - b) <= 12
                    ) {
                        flatLightWallInSlice++
                    }
                }
            }
            if (flatLightWallInSlice == laneOffsets.size) {
                wallHits++
                if (wallHits >= 3) return true
            }
        }
        return false
    }

    fun hasTrueRedTargetBox(bitmap: Bitmap, cx: Int, cy: Int, tileSize: Float): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val inR = (tileSize * 0.22f).toInt().coerceAtLeast(4)
        val inStep = (inR / 2).coerceAtLeast(2)
        var inRed = 0
        var inTot = 0
        var iy = (cy - inR).coerceAtLeast(0)
        val iyEnd = (cy + inR).coerceAtMost(h - 1)
        val ixStart = (cx - inR).coerceAtLeast(0)
        val ixEnd = (cx + inR).coerceAtMost(w - 1)
        while (iy <= iyEnd) {
            var ix = ixStart
            while (ix <= ixEnd) {
                inTot++
                if (isTargetRed(bitmap.getPixel(ix, iy))) inRed++
                ix += inStep
            }
            iy += inStep
        }
        if (inTot > 0 && (inRed.toFloat() / inTot.toFloat()) > 0.25f) return false

        val minR = (tileSize * 0.34f).toInt()
        val maxR = (tileSize * 0.62f).toInt()
        val dSpan = (tileSize * 0.25f).toInt().coerceAtLeast(10)
        val dStep = (dSpan / 6).coerceAtLeast(2)
        var vSides = 0
        var hSides = 0

        if (hasContinuousRedEdge(bitmap, (cx - maxR).coerceAtLeast(0), (cx - minR).coerceAtLeast(0), cy, true, dSpan, dStep)) vSides++
        if (hasContinuousRedEdge(bitmap, (cx + minR).coerceAtMost(w - 1), (cx + maxR).coerceAtMost(w - 1), cy, true, dSpan, dStep)) vSides++
        if (hasContinuousRedEdge(bitmap, (cy + minR).coerceAtMost(h - 1), (cy + maxR).coerceAtMost(h - 1), cx, false, dSpan, dStep)) hSides++
        if (hasContinuousRedEdge(bitmap, (cy - maxR).coerceAtLeast(0), (cy - minR).coerceAtLeast(0), cx, false, dSpan, dStep)) hSides++

        return vSides >= 1 && hSides >= 1
    }

    private fun hasContinuousRedEdge(
        bitmap: Bitmap,
        start: Int,
        end: Int,
        centerAlong: Int,
        verticalEdge: Boolean,
        dSpan: Int,
        dStep: Int
    ): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        for (coord in start..end step 2) {
            var redCount = 0
            var d = -dSpan
            while (d <= dSpan) {
                val px = if (verticalEdge) coord else (centerAlong + d).coerceIn(0, w - 1)
                val py = if (verticalEdge) (centerAlong + d).coerceIn(0, h - 1) else coord
                if (isTargetRed(bitmap.getPixel(px, py))) redCount++
                d += dStep
            }
            if (redCount >= 7) return true
        }
        return false
    }

    fun isHpBarFilled(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        val isGreen = g >= 85 && (g - r) >= 14 && (g - b) >= 8
        val isYellow = r >= 165 && g >= 140 && b <= 70
        val isRed = r >= 145 && g <= 75 && b <= 75 && (r - g) >= 75
        return isGreen || isYellow || isRed
    }

    fun isMpBarBlue(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b >= 130 && r <= 95 && (b - r) >= 60
    }

    fun isBarEmptyDark(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 8..65 && g in 8..65 && b in 8..70 && abs(r - g) < 20
    }

    fun isMonsterHpBarPixel(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        val brightHpGreen = g >= 158 && r <= 68 && b <= 80 && (g - r) >= 105 && (g - b) >= 100
        val brightHpYellow = r >= 210 && g >= 190 && b <= 48 && (r - b) >= 165 && abs(r - g) <= 45
        val brightHpOrange = r >= 215 && g in 85..160 && b <= 42 && (r - b) >= 175 && (r - g) >= 55
        val brightHpRed = r >= 180 && g <= 48 && b <= 48 && (r - g) >= 140 && (r - b) >= 140
        return brightHpGreen || brightHpYellow || brightHpOrange || brightHpRed
    }

    fun isTargetRed(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r >= 130 && g <= 68 && b <= 68 && (r - g) >= 75 && (r - b) >= 75
    }

    fun isWoodenFence(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return r in 115..195 && g in 36..72 && b <= 22 && (r - g) >= 75
    }

    fun isWater(pixel: Int): Boolean {
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)
        return b > 140 && b > r + 40 && b > g + 15
    }

    fun isPureVoidBlack(pixel: Int): Boolean =
        Color.red(pixel) < 14 && Color.green(pixel) < 14 && Color.blue(pixel) < 14
}
