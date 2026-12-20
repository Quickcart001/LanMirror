package com.example.lanmirror

import android.app.Activity
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import android.os.Looper
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MirrorService : Service() {

    companion object {
        // >>> CHANGE THESE TO YOUR DEPLOYED CLOUD RELAY URL AND ROOM <<<
        const val RELAY_BASE_URL = "https://lanmirror-relay.onrender.com"
        const val ROOM_ID = "rafik-01"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.example.lanmirror.ACTION_STOP"
        private const val CHANNEL_ID = "lan_mirror"
        private const val NOTIF_ID = 1001

        @Volatile
        var isRunning: Boolean = false

        @Volatile
        var statusMessage: String = "Idle — waiting for capture permission"

        @Volatile
        var onStatusChanged: (() -> Unit)? = null

        fun updateStatus(msg: String) {
            statusMessage = msg
            onStatusChanged?.invoke()
        }
    }

    private val running = AtomicBoolean(false)
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val frameCount = AtomicLong(0)
    private val sentCount = AtomicLong(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jpegBuffer = ByteArrayOutputStream(32 * 1024)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null

    @Volatile
    private var stoppedByUser: Boolean = false

    @Volatile
    private var cloudState: String = "Idle"

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            cloudState = "Stopped by system"
            cleanup()
            updateStatus("Stopped by system.")
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshStatus() {
        updateStatus(
            (if (running.get()) "CLOUD STREAMING" else "STOPPED") + "\n" +
                "Room: $ROOM_ID\n" +
                "Cloud: $cloudState\n" +
                "Captured: ${frameCount.get()} | Uploaded: ${sentCount.get()}"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stoppedByUser = true
            cloudState = "Stopped by user"
            cleanup()
            updateStatus("Stopped — tap Start Screen Mirror to restart.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        stoppedByUser = false
        isRunning = true
        running.set(true)
        cloudState = "Starting..."
        refreshStatus()

        try {
            startForegroundCompat()
        } catch (e: Exception) {
            isRunning = false
            running.set(false)
            cloudState = "Foreground ERR: ${e.message}"
            refreshStatus()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -999) ?: -999
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode == Activity.RESULT_OK && data != null && mediaProjection == null) {
            try {
                startProjection(resultCode, data)
                startCloudUploader()
            } catch (e: Exception) {
                cloudState = "Projection ERR: ${e.javaClass.simpleName}: ${e.message}"
                refreshStatus()
            }
        }
        return START_NOT_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (!stoppedByUser) {
            val restartIntent = Intent(applicationContext, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pending = PendingIntent.getActivity(
                applicationContext,
                999,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            val alarmManager = getSystemService(AlarmManager::class.java)
            try {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 2000L,
                    pending
                )
            } catch (_: SecurityException) {
                alarmManager.set(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 2000L,
                    pending
                )
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LanMirror Cloud",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }

        val stopIntent = Intent(this, MirrorService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            0,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LanMirror Cloud active")
            .setContentText("Sending to room: $ROOM_ID")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stopPendingIntent)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notification, type)
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        val manager = getSystemService(MediaProjectionManager::class.java)
        val projection = manager.getMediaProjection(resultCode, data)
            ?: throw IllegalStateException("getMediaProjection returned null")
        mediaProjection = projection

        val wm = getSystemService(WindowManager::class.java)
        val (rawW, rawH, density) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val b = wm.currentWindowMetrics.bounds
            Triple(b.width(), b.height(), resources.displayMetrics.densityDpi)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Triple(dm.widthPixels, dm.heightPixels, dm.densityDpi)
        }

        // 1/3 resolution keeps frame size small (~15-25 KB) for low latency on SIM data
        val width = ((rawW / 3) / 2 * 2).coerceAtLeast(2)
        val height = ((rawH / 3) / 2 * 2).coerceAtLeast(2)

        val thread = HandlerThread("LanMirrorImageThread").apply { start() }
        imageThread = thread
        val imageHandler = Handler(thread.looper)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ ir ->
            val image = try {
                ir.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                buffer.rewind()

                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * image.width

                val rawBitmap = Bitmap.createBitmap(
                    image.width + rowPadding / pixelStride,
                    image.height,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(buffer)
                val finalBitmap = if (rowPadding == 0) {
                    rawBitmap
                } else {
                    Bitmap.createBitmap(rawBitmap, 0, 0, image.width, image.height).also {
                        rawBitmap.recycle()
                    }
                }

                jpegBuffer.reset()
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 30, jpegBuffer)
                finalBitmap.recycle()
                latestJpeg.set(jpegBuffer.toByteArray())
                frameCount.incrementAndGet()
            } catch (e: Exception) {
                cloudState = "Frame ERR: ${e.message}"
                refreshStatus()
            } finally {
                image.close()
            }
        }, imageHandler)

        projection.registerCallback(projectionCallback, mainHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "LanMirrorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            imageHandler
        )
    }

    private fun startCloudUploader() {
        Thread {
            val uploadEndpoint = "${RELAY_BASE_URL.trimEnd('/')}/upload?room=$ROOM_ID"
            var lastSentId = -1L

            while (running.get()) {
                val currentId = frameCount.get()
                val frame = latestJpeg.get()
                if (frame != null && currentId != lastSentId) {
                    try {
                        val conn = (URL(uploadEndpoint).openConnection() as HttpURLConnection).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 3000
                            readTimeout = 3000
                            useCaches = false
                            setRequestProperty("Content-Type", "image/jpeg")
                            setRequestProperty("Connection", "keep-alive")
                            setFixedLengthStreamingMode(frame.size)
                        }
                        conn.outputStream.use { it.write(frame) }
                        val code = conn.responseCode
                        conn.disconnect()

                        if (code in 200..299) {
                            lastSentId = currentId
                            val n = sentCount.incrementAndGet()
                            if (n == 1L || n % 10L == 0L) {
                                cloudState = "Connected (HTTP $code)"
                                refreshStatus()
                            }
                        } else {
                            cloudState = "Relay HTTP $code"
                            refreshStatus()
                        }
                    } catch (e: Exception) {
                        cloudState = "Upload ERR: ${e.javaClass.simpleName}"
                        refreshStatus()
                        Thread.sleep(400)
                    }
                }
                Thread.sleep(150)
            }
        }.start()
    }

    private fun cleanup() {
        running.set(false)
        isRunning = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
        imageThread?.quitSafely()
        imageThread = null
        try { mediaProjection?.unregisterCallback(projectionCallback) } catch (_: Exception) {}
        mediaProjection = null
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }
}
