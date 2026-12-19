package com.example.lanmirror

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MirrorService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        private const val CHANNEL_ID = "lan_mirror"
        private const val NOTIF_ID = 1001
        private const val PORT = 8080

        @Volatile
        var statusMessage: String = "Idle — tap Start LAN Mirror (:8080)"

        @Volatile
        var onStatusChanged: (() -> Unit)? = null

        fun updateStatus(msg: String) {
            statusMessage = msg
            onStatusChanged?.invoke()
        }
    }

    private val running = AtomicBoolean(false)
    private val latestJpeg = AtomicReference<ByteArray?>(null)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var serverSocket: ServerSocket? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            updateStatus("Stopped by system (MediaProjection onStop).")
            cleanup()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        updateStatus("onStartCommand reached...")

        try {
            startForegroundCompat()
            updateStatus("Foreground started, opening port $PORT...")
        } catch (e: Exception) {
            updateStatus("Foreground error: ${e.javaClass.simpleName}: ${e.message}")
            return START_NOT_STICKY
        }

        // Start HTTP server immediately so Chrome can connect even if projection fails
        startHttpServer()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, -1) ?: -1
        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }

        if (resultCode != -1 && data != null && mediaProjection == null) {
            try {
                startProjection(resultCode, data)
            } catch (e: Exception) {
                updateStatus("Projection error: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return START_NOT_STICKY
    }
    private fun startForegroundCompat() {
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "LAN Screen Mirror",
                NotificationManager.IMPORTANCE_LOW
            )
            manager.createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LAN Mirror active")
            .setContentText("Streaming on port $PORT")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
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

        val metrics = resources.displayMetrics
        val width = (metrics.widthPixels / 2).coerceAtLeast(1)
        val height = (metrics.heightPixels / 2).coerceAtLeast(1)
        val density = metrics.densityDpi

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        projection.registerCallback(projectionCallback, mainHandler)

        virtualDisplay = projection.createVirtualDisplay(
            "LanMirrorDisplay",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler
        )

        reader.setOnImageAvailableListener({ ir ->
            val image = ir.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                val plane = image.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * width

                val rawBitmap = Bitmap.createBitmap(
                    width + rowPadding / pixelStride,
                    height,
                    Bitmap.Config.ARGB_8888
                )
                rawBitmap.copyPixelsFromBuffer(plane.buffer)
                val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, width, height)
                rawBitmap.recycle()

                val out = ByteArrayOutputStream()
                cropped.compress(Bitmap.CompressFormat.JPEG, 55, out)
                cropped.recycle()
                latestJpeg.set(out.toByteArray())
            } catch (e: Exception) {
                updateStatus("Frame error: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                image.close()
            }
        }, mainHandler)
    }

    private fun startHttpServer() {
        if (running.getAndSet(true)) return
        Thread {
            try {
                val socket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
                serverSocket = socket
                updateStatus("RUNNING — HTTP server listening on port $PORT")
                while (running.get()) {
                    val client = socket.accept()
                    Thread { handleClient(client) }.start()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    updateStatus("Server error: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }.start()
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { sock ->
                val out = BufferedOutputStream(sock.getOutputStream())
                val header = (
                    "HTTP/1.0 200 OK\r\n" +
                        "Cache-Control: no-cache\r\n" +
                        "Connection: close\r\n" +
                        "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
                    ).toByteArray()
                out.write(header)
                out.flush()

                while (running.get() && !sock.isClosed) {
                    val frame = latestJpeg.get()
                    if (frame != null) {
                        val partHeader = (
                            "--frame\r\n" +
                                "Content-Type: image/jpeg\r\n" +
                                "Content-Length: ${frame.size}\r\n\r\n"
                            ).toByteArray()
                        out.write(partHeader)
                        out.write(frame)
                        out.write("\r\n".toByteArray())
                        out.flush()
                    }
                    Thread.sleep(100)
                }
            }
        } catch (_: Exception) {
            // Browser tab closed or refreshed
        }
    }

    private fun cleanup() {
        running.set(false)
        try { serverSocket?.close() } catch (_: Exception) {}
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection = null
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }
}
