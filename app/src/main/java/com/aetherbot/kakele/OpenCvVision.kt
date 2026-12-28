package com.aetherbot.kakele

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * v140: Módulo de visão acelerada por OpenCV nativo (C++).
 * - Inicializa de forma segura (se rodar em testes JVM/Robolectric sem .so, apenas retorna false).
 * - Acelera busca de ícones/botões na tela via Imgproc.matchTemplate (TM_CCOEFF_NORMED).
 */
object OpenCvVision {

    @Volatile
    var isReady: Boolean = false
        private set

    fun init(): Boolean {
        if (isReady) return true
        isReady = try {
            OpenCVLoader.initLocal()
        } catch (_: Throwable) {
            false
        }
        return isReady
    }

    fun findTemplateOnScreen(
        frame: Bitmap,
        templateArgb: IntArray,
        gridSize: Int,
        patchSize: Int,
        minScore: Double = 0.78
    ): PointF? {
        if (!isReady || templateArgb.size != gridSize * gridSize) return null
        if (frame.width <= patchSize || frame.height <= patchSize) return null

        var frameMat: Mat? = null
        var frameRgb: Mat? = null
        var tplBmp: Bitmap? = null
        var tplSmallMat: Mat? = null
        var tplMat: Mat? = null
        var tplRgb: Mat? = null
        var result: Mat? = null

        return try {
            frameMat = Mat()
            Utils.bitmapToMat(frame, frameMat)
            frameRgb = Mat()
            Imgproc.cvtColor(frameMat, frameRgb, Imgproc.COLOR_RGBA2RGB)

            tplBmp = Bitmap.createBitmap(templateArgb, gridSize, gridSize, Bitmap.Config.ARGB_8888)
            tplSmallMat = Mat()
            Utils.bitmapToMat(tplBmp, tplSmallMat)
            tplMat = Mat()
            Imgproc.resize(tplSmallMat, tplMat, Size(patchSize.toDouble(), patchSize.toDouble()))
            tplRgb = Mat()
            Imgproc.cvtColor(tplMat, tplRgb, Imgproc.COLOR_RGBA2RGB)

            val resCols = frameRgb.cols() - tplRgb.cols() + 1
            val resRows = frameRgb.rows() - tplRgb.rows() + 1
            if (resCols <= 0 || resRows <= 0) return null

            result = Mat(resRows, resCols, CvType.CV_32FC1)
            Imgproc.matchTemplate(frameRgb, tplRgb, result, Imgproc.TM_CCOEFF_NORMED)
            val mmr = Core.minMaxLoc(result)
            if (mmr.maxVal >= minScore) {
                val cx = (mmr.maxLoc.x + patchSize * 0.5).toFloat()
                val cy = (mmr.maxLoc.y + patchSize * 0.5).toFloat()
                PointF(cx, cy)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { result?.release() }
            runCatching { tplRgb?.release() }
            runCatching { tplMat?.release() }
            runCatching { tplSmallMat?.release() }
            runCatching { tplBmp?.recycle() }
            runCatching { frameRgb?.release() }
            runCatching { frameMat?.release() }
        }
    }
}
