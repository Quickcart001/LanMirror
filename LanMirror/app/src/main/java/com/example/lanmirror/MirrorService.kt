package com.example.lanmirror

import android.app.Activity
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
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class MirrorService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.example.lanmirror.ACTION_STOP"
        private const val CHANNEL_ID = "lan_mirror"
        private const val NOTIF_ID = 1001
        private const val PORT = 8080

        @Volatile
        var isRunning: Boolean = false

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
    private val frameCount = AtomicLong(0)
    private val activeClients = AtomicInteger(0)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val jpegBuffer = ByteArrayOutputStream(64 * 1024)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var imageThread: HandlerThread? = null
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var projState: String = "Not started"

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            projState = "Stopped"
            cleanup()
            updateStatus("Stopped by system.")
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun refreshStatus() {
        updateStatus(
            (if (running.get()) "RUNNING on port $PORT" else "STOPPED") + "\n" +
                "Projection: $projState\n" +
                "Frames captured: ${frameCount.get()} | Viewers: ${activeClients.get()}"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            projState = "Stopped by user"
            cleanup()
            updateStatus("Stopped — tap Start LAN Mirror (:8080) to restart.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        projState = "Starting..."
        refreshStatus()

        try {
            startForegroundCompat()
            projState = "Foreground OK"
            refreshStatus()
        } catch (e: Exception) {
            isRunning = false
            projState = "Foreground ERR: ${e.javaClass.simpleName}: ${e.message}"
            refreshStatus()
            return START_NOT_STICKY
        }

        startHttpServer()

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
            } catch (e: Exception) {
                projState = "Projection ERR: ${e.javaClass.simpleName}: ${e.message}"
                refreshStatus()
            }
        } else if (mediaProjection == null) {
            projState = "Skipped (code=$resultCode, dataNull=${data == null})"
            refreshStatus()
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
            .setContentTitle("LAN Mirror active")
            .setContentText("Streaming on port $PORT")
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

        val width = ((rawW / 2) / 2 * 2).coerceAtLeast(2)
        val height = ((rawH / 2) / 2 * 2).coerceAtLeast(2)

        val thread = HandlerThread("LanMirrorImageThread").apply { start() }
        imageThread = thread
        val imageHandler = Handler(thread.looper)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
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
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 60, jpegBuffer)
                finalBitmap.recycle()
                latestJpeg.set(jpegBuffer.toByteArray())

                val count = frameCount.incrementAndGet()
                if (count == 1L || count % 15L == 0L) {
                    projState = "Capturing (${image.width}x${image.height})"
                    refreshStatus()
                }
            } catch (e: Exception) {
                projState = "Frame ERR: ${e.javaClass.simpleName}: ${e.message}"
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

        projState = "VirtualDisplay OK (${width}x${height})"
        refreshStatus()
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
                refreshStatus()
                while (running.get()) {
                    val client = socket.accept()
                    Thread { handleClient(client) }.start()
                }
            } catch (e: Exception) {
                if (running.get()) {
                    projState = "Server ERR: ${e.javaClass.simpleName}: ${e.message}"
                    refreshStatus()
                }
            }
        }.start()
    }

    private fun handleClient(client: Socket) {
        try {
            client.use { sock ->
                sock.soTimeout = 10000
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val path = requestLine.split(" ").getOrNull(1) ?: "/"

                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                }

                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                when {
                    path.startsWith("/favicon.ico") -> {
                        out.write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                        out.flush()
                    }
                    path.startsWith("/stream") -> serveMjpegStream(sock, out)
                    else -> serveHtmlViewer(out)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun serveHtmlViewer(out: BufferedOutputStream) {
        val frames = frameCount.get()
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8" />
              <title>LanMirror Live</title>
              <style>
                body { margin: 0; background: #111; color: #eee; font-family: sans-serif; text-align: center; }
                header { padding: 10px; background: #1e1e1e; font-size: 14px; }
                img { max-width: 100%; max-height: calc(100vh - 46px); margin-top: 6px; border: 1px solid #333; }
              </style>
            </head>
            <body>
              <header>LanMirror Live &mdash; $projState &mdash; Frames: <b>$frames</b></header>
              <img src="/stream" alt="Waiting for screen frame from phone..." />
            </body>
            </html>
        """.trimIndent().toByteArray()

        val header = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${html.size}\r\n" +
                "Cache-Control: no-cache\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray()
        out.write(header)
        out.write(html)
        out.flush()
    }

    private fun serveMjpegStream(sock: Socket, out: BufferedOutputStream) {
        activeClients.incrementAndGet()
        refreshStatus()
        try {
            val header = (
                "HTTP/1.0 200 OK\r\n" +
                    "Cache-Control: no-cache\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=frame\r\n\r\n"
                ).toByteArray()
            out.write(header)
            out.flush()

            var lastSentId = -1L
            while (running.get() && !sock.isClosed) {
                val currentId = frameCount.get()
                val frame = latestJpeg.get()
                if (frame != null && currentId != lastSentId) {
                    val partHeader = (
                        "--frame\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame.size}\r\n\r\n"
                        ).toByteArray()
                    out.write(partHeader)
                    out.write(frame)
                    out.write("\r\n".toByteArray())
                    out.flush()
                    lastSentId = currentId
                } else {
                    Thread.sleep(16)
                }
            }
        } finally {
            activeClients.decrementAndGet()
            refreshStatus()
        }
    }

    private fun cleanup() {
        running.set(false)
        isRunning = false
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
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
