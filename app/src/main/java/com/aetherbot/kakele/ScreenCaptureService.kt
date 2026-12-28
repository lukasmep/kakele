package com.aetherbot.kakele

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager

class ScreenCaptureService : Service() {

    companion object {
        private const val CHANNEL_ID = "aetherbot_capture_channel"
        private const val NOTIF_ID = 1401
        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_DATA = "extra_data"

        @Volatile
        private var instance: ScreenCaptureService? = null

        val isActive: Boolean
            get() = instance?.mediaProjection != null && instance?.virtualDisplay != null

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ScreenCaptureService::class.java))
        }

        fun captureLatestBitmap(): Bitmap? {
            return instance?.acquireBitmapInternal()
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var capWidth = 0
    private var capHeight = 0
    private var capDpi = 0
    private val lock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        val ht = HandlerThread("AetherBotCaptureThread")
        ht.start()
        captureThread = ht
        captureHandler = Handler(ht.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_DATA)
        if (resultCode != 0 && data != null) {
            setupProjection(resultCode, data)
        } else {
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun setupProjection(resultCode: Int, data: Intent) {
        synchronized(lock) {
            releaseProjectionLocked()
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull() ?: run {
                stopSelf()
                return
            }
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    synchronized(lock) {
                        releaseProjectionLocked()
                    }
                    stopSelf()
                }
            }, captureHandler)
            mediaProjection = proj
            ensureVirtualDisplayLocked()
        }
    }

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)
        return Triple(
            dm.widthPixels.coerceAtLeast(320),
            dm.heightPixels.coerceAtLeast(240),
            dm.densityDpi.coerceAtLeast(160)
        )
    }

    /**
     * v141: No Android 14/15 (targetSdk 34), recriar VirtualDisplay com createVirtualDisplay()
     * na rotação (retrato -> paisagem) lança SecurityException.
     * Usamos virtualDisplay.resize() + setSurface() para trocar orientação sem derrubar a captura!
     */
    private fun ensureVirtualDisplayLocked() {
        val proj = mediaProjection ?: return
        val (w, h, dpi) = readDisplayMetrics()
        if (w == capWidth && h == capHeight && imageReader != null && virtualDisplay != null) return

        capWidth = w
        capHeight = h
        capDpi = dpi

        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val oldReader = imageReader
        imageReader = newReader

        val existingVd = virtualDisplay
        if (existingVd != null) {
            runCatching {
                existingVd.setSurface(newReader.surface)
                existingVd.resize(w, h, dpi)
            }.onFailure {
                releaseProjectionLocked()
            }
            runCatching { oldReader?.close() }
        } else {
            runCatching { oldReader?.close() }
            virtualDisplay = runCatching {
                proj.createVirtualDisplay(
                    "AetherBotCapture",
                    w,
                    h,
                    dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    newReader.surface,
                    null,
                    captureHandler
                )
            }.getOrNull()
        }
    }

    private fun acquireBitmapInternal(): Bitmap? {
        synchronized(lock) {
            if (mediaProjection == null) return null
            val (curW, curH, _) = readDisplayMetrics()
            if (curW != capWidth || curH != capHeight) {
                ensureVirtualDisplayLocked()
                return null
            }
            val reader = imageReader ?: return null
            val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return null
            return try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * capWidth
                val paddedWidth = capWidth + rowPadding / pixelStride
                val rawBmp = Bitmap.createBitmap(paddedWidth, capHeight, Bitmap.Config.ARGB_8888)
                rawBmp.copyPixelsFromBuffer(buffer)
                if (paddedWidth == capWidth) {
                    rawBmp
                } else {
                    val cropped = Bitmap.createBitmap(rawBmp, 0, 0, capWidth, capHeight)
                    rawBmp.recycle()
                    cropped
                }
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { image.close() }
            }
        }
    }

    private fun releaseProjectionLocked() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        capWidth = 0
        capHeight = 0
    }

    override fun onDestroy() {
        synchronized(lock) {
            releaseProjectionLocked()
        }
        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "AetherBot Captura Rápida",
                NotificationManager.IMPORTANCE_LOW
            )
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("AetherBot v141")
            .setContentText("Captura contínua (MediaProjection) ativa")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }
}
