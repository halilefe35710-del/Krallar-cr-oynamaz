package com.ajan3169.cyclesim

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.nio.ByteBuffer

/**
 * Foreground service (foregroundServiceType=mediaProjection) that mirrors the screen into an
 * ImageReader at about 5 frames per second and feeds each frame to the BotPipeline.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCapture"
        const val ACTION_START = "com.ajan3169.cyclesim.action.START_CAPTURE"
        const val ACTION_STOP = "com.ajan3169.cyclesim.action.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        private const val CHANNEL_ID = "hogcycle_capture"
        private const val NOTIFICATION_ID = 4107
        private const val FRAME_INTERVAL_MS = 200L
        private const val CAPTURE_MAX_DIMENSION = 1280

        // Same value as ImageFormat.RGBA_8888 (0x1); PixelFormat is available on every API level.
        private const val FORMAT_RGBA_8888 = PixelFormat.RGBA_8888

        @Volatile
        var isCapturing: Boolean = false
            private set

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, ScreenCaptureService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            ContextCompat.startForegroundService(context, intent)
        }
    }

    private val captureLock = Any()
    private var projection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var pipeline: BotPipeline? = null

    @Volatile
    private var active = false
    private var lastFrameMs = 0L
    private var frameBitmap: Bitmap? = null
    private var frameBytes: ByteArray? = null
    private var frameBuffer: ByteBuffer? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (intent != null && action == ACTION_START) {
            handleStart(intent)
        } else if (action == ACTION_STOP) {
            AppLog.i(TAG, "Stop capture requested")
            teardown()
            stopSelf()
        } else {
            AppLog.w(TAG, "Ignoring start command without a known action")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        teardown()
        super.onDestroy()
    }

    private fun handleStart(intent: Intent) {
        promoteToForeground()
        if (isCapturing) {
            AppLog.i(TAG, "Capture already running")
            return
        }
        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (resultCode != Activity.RESULT_OK || data == null) {
            AppLog.e(TAG, "Missing MediaProjection consent data")
            teardown()
            stopSelf()
            return
        }
        try {
            beginCapture(resultCode, data)
        } catch (e: Exception) {
            AppLog.e(TAG, "Could not start screen capture", e)
            teardown()
            stopSelf()
        }
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "Screen analysis", NotificationManager.IMPORTANCE_LOW)
        manager.createNotificationChannel(channel)

        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP), flags
        )
        val openIntent = PendingIntent.getActivity(this, 2, Intent(this, MainActivity::class.java), flags)
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_delete), "Stop capture", stopIntent
        ).build()

        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("HogCycleSim is reading the screen")
            .setContentText("Tap to open controls")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(stopAction)
            .build()
    }

    private fun beginCapture(resultCode: Int, data: Intent) {
        val size = DisplayUtils.realSize(this)
        val realW = size.first
        val realH = size.second
        val scale = minOf(1f, CAPTURE_MAX_DIMENSION / maxOf(realW, realH).toFloat())
        val capW = maxOf(64, (realW * scale).toInt())
        val capH = maxOf(64, (realH * scale).toInt())
        val dpi = resources.displayMetrics.densityDpi

        val manager = getSystemService(MediaProjectionManager::class.java)
        val proj = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("MediaProjection unavailable")
        projection = proj

        val thread = HandlerThread("hog-capture")
        thread.start()
        captureThread = thread
        val handler = Handler(thread.looper)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                AppLog.w(TAG, "MediaProjection stopped by the system or user")
                stopSelf()
            }
        }
        projectionCallback = callback
        proj.registerCallback(callback, handler)

        val botPipeline = BotPipeline(this)
        botPipeline.attach()
        pipeline = botPipeline
        lastFrameMs = 0L
        active = true

        val reader = ImageReader.newInstance(capW, capH, FORMAT_RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r -> onImageAvailable(r) }, handler)
        virtualDisplay = proj.createVirtualDisplay(
            "HogCycleCapture", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )

        isCapturing = true
        AppLog.i(TAG, "Capture started: ${capW}x$capH from ${realW}x$realH, about ${1000 / FRAME_INTERVAL_MS} fps")
        RunController.notifyCaptureReady(applicationContext)
    }

    private fun onImageAvailable(reader: ImageReader) {
        synchronized(captureLock) {
            if (!active) {
                drain(reader)
                return
            }
            var image: Image? = null
            try {
                image = reader.acquireLatestImage()
                if (image == null) return
                val now = SystemClock.elapsedRealtime()
                if (now - lastFrameMs < FRAME_INTERVAL_MS) return
                if (RunController.state == RunState.STOPPED) return
                lastFrameMs = now
                val bitmap = imageToBitmap(image) ?: return
                pipeline?.process(bitmap, now)
            } catch (e: Exception) {
                AppLog.e(TAG, "Frame processing failed", e)
            } finally {
                image?.close()
            }
        }
    }

    private fun drain(reader: ImageReader) {
        try {
            reader.acquireLatestImage()?.close()
        } catch (e: Exception) {
            AppLog.w(TAG, "Could not drain image: ${e.message}")
        }
    }

    /** Copies plane 0 row by row, dropping rowStride padding so frames never skew diagonally. */
    private fun imageToBitmap(image: Image): Bitmap? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride != 4) {
            AppLog.w(TAG, "Unexpected pixel stride $pixelStride")
            return null
        }
        val rowBytes = width * 4
        if (rowStride < rowBytes) return null

        val existing = frameBitmap
        val needNew = existing == null || existing.width != width || existing.height != height || frameBytes == null
        if (needNew) {
            existing?.recycle()
            val newBytes = ByteArray(rowBytes * height)
            frameBytes = newBytes
            frameBuffer = ByteBuffer.wrap(newBytes)
            frameBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        val bytes = frameBytes ?: return null
        val buffer = frameBuffer ?: return null
        val bitmap = frameBitmap ?: return null

        val source = plane.buffer
        for (row in 0 until height) {
            val rowStart = row * rowStride
            val available = source.limit() - rowStart
            val count = minOf(rowBytes, available)
            if (count <= 0) break
            source.position(rowStart)
            source.get(bytes, row * rowBytes, count)
        }
        buffer.rewind()
        bitmap.copyPixelsFromBuffer(buffer)
        return bitmap
    }

    private fun teardown() {
        isCapturing = false
        active = false
        RunController.stop()
        pipeline?.detach()
        pipeline = null

        synchronized(captureLock) {
            val reader = imageReader
            imageReader = null
            val display = virtualDisplay
            virtualDisplay = null
            val proj = projection
            projection = null
            val callback = projectionCallback
            projectionCallback = null
            val thread = captureThread
            captureThread = null

            try {
                reader?.setOnImageAvailableListener(null, null)
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not clear image listener: ${e.message}")
            }
            try {
                display?.release()
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not release VirtualDisplay: ${e.message}")
            }
            try {
                reader?.close()
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not close ImageReader: ${e.message}")
            }
            try {
                if (proj != null) {
                    if (callback != null) proj.unregisterCallback(callback)
                    proj.stop()
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "Could not stop MediaProjection: ${e.message}")
            }
            thread?.quitSafely()
            frameBitmap?.recycle()
            frameBitmap = null
            frameBytes = null
            frameBuffer = null
        }
        AppLog.i(TAG, "Capture released")
    }
}
