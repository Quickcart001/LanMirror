package com.example.lanmirror

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var statusDot: TextView
    private lateinit var statusBadgeText: TextView
    private lateinit var urlBoxText: TextView
    private lateinit var detailStatusText: TextView

    private val viewerUrl: String
        get() = "${MirrorService.RELAY_BASE_URL.trimEnd('/')}/?room=${MirrorService.ROOM_ID}"

    private val projectionManager by lazy {
        getSystemService(MediaProjectionManager::class.java)
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            try {
                MirrorService.statusMessage = "Starting cloud mirror service..."
                val intent = Intent(this, MirrorService::class.java).apply {
                    putExtra(MirrorService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(MirrorService.EXTRA_DATA, data)
                }
                ContextCompat.startForegroundService(this, intent)
                refreshStatus()
                // Minimize app silently right after permission is granted
                moveTaskToBack(true)
            } catch (e: Exception) {
                MirrorService.statusMessage = "Start failed: ${e.javaClass.simpleName}: ${e.message}"
                refreshStatus()
            }
        } else {
            MirrorService.statusMessage = "Screen capture permission cancelled."
            refreshStatus()
        }
    }

    private val statusListener: () -> Unit = {
        runOnUiThread { refreshStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.hide()

        val dp = { v: Int -> (v * resources.displayMetrics.density).toInt() }

        val rootScroll = ScrollView(this).apply {
            isFillViewport = true
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(
                    Color.parseColor("#0B1220"),
                    Color.parseColor("#112240"),
                    Color.parseColor("#1A1333")
                )
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(42), dp(20), dp(28))
        }

        val title = TextView(this).apply {
            text = "LanMirror"
            textSize = 30f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val subtitle = TextView(this).apply {
            text = "Cloud screen stream over SIM mobile data"
            textSize = 13f
            setTextColor(Color.parseColor("#A8B8D8"))
            setPadding(0, dp(2), 0, dp(16))
        }

        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = glassPill("#26FFFFFF", "#40FFFFFF", dp(50).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(20) }
        }

        statusDot = TextView(this).apply {
            text = "●"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, 0, dp(8), 0)
        }

        statusBadgeText = TextView(this).apply {
            text = "IDLE"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
        }
        badgeRow.addView(statusDot)
        badgeRow.addView(statusBadgeText)

        // Glass Card 1: Cloud Viewer URL
        val urlCard = createGlassCard(dp)
        val urlHeader = TextView(this).apply {
            text = "CLOUD VIEWER URL"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#93C5FD"))
            letterSpacing = 0.1f
        }
        urlBoxText = TextView(this).apply {
            text = viewerUrl
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(12))
        }
        val copyBtn = Button(this).apply {
            text = "Copy Viewer Link"
            isAllCaps = false
            textSize = 13f
            setTextColor(Color.WHITE)
            background = glassPill("#3338BDF8", "#6638BDF8", dp(16).toFloat())
            setOnClickListener {
                val cb = getSystemService(ClipboardManager::class.java)
                cb.setPrimaryClip(ClipData.newPlainText("LanMirror URL", viewerUrl))
                Toast.makeText(this@MainActivity, "Copied: $viewerUrl", Toast.LENGTH_SHORT).show()
            }
        }
        urlCard.addView(urlHeader)
        urlCard.addView(urlBoxText)
        urlCard.addView(copyBtn)

        // Glass Card 2: Controls
        val actionCard = createGlassCard(dp)
        val startButton = Button(this).apply {
            text = "Start Screen Mirror"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#2563EB"), Color.parseColor("#38BDF8"))
            ).apply { cornerRadius = dp(18).toFloat() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(52)
            ).apply { bottomMargin = dp(12) }
            setOnClickListener {
                captureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
        }

        val stopButton = Button(this).apply {
            text = "Stop"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.parseColor("#FCA5A5"))
            background = glassPill("#33EF4444", "#66EF4444", dp(16).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                val stopIntent = Intent(this@MainActivity, MirrorService::class.java).apply {
                    action = MirrorService.ACTION_STOP
                }
                startService(stopIntent)
            }
        }

        val refreshButton = Button(this).apply {
            text = "Refresh"
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            background = glassPill("#24FFFFFF", "#40FFFFFF", dp(16).toFloat())
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
                marginStart = dp(6)
            }
            setOnClickListener { refreshStatus() }
        }

        btnRow.addView(stopButton)
        btnRow.addView(refreshButton)
        actionCard.addView(startButton)
        actionCard.addView(btnRow)

        // Glass Card 3: Diagnostics
        val statusCard = createGlassCard(dp)
        val statusHeader = TextView(this).apply {
            text = "LIVE TELEMETRY"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#A5B4FC"))
            letterSpacing = 0.1f
        }
        detailStatusText = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(0, dp(8), 0, 0)
            setTextIsSelectable(true)
        }
        statusCard.addView(statusHeader)
        statusCard.addView(detailStatusText)

        container.addView(title)
        container.addView(subtitle)
        container.addView(badgeRow)
        container.addView(urlCard)
        container.addView(actionCard)
        container.addView(statusCard)

        rootScroll.addView(container)
        setContentView(rootScroll)
        refreshStatus()

        // Auto-trigger capture permission popup on launch (boot / task-swipe restart)
        if (!MirrorService.isRunning) {
            captureLauncher.launch(projectionManager.createScreenCaptureIntent())
        }
    }

    private fun createGlassCard(dp: (Int) -> Int): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(Color.parseColor("#1FFFFFFF"))
                setStroke(dp(1), Color.parseColor("#38FFFFFF"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(16) }
        }
    }

    private fun glassPill(fillHex: String, strokeHex: String, radius: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(Color.parseColor(fillHex))
            setStroke(2, Color.parseColor(strokeHex))
        }
    }

    override fun onResume() {
        super.onResume()
        MirrorService.onStatusChanged = statusListener
        refreshStatus()
    }

    override fun onPause() {
        super.onPause()
        if (MirrorService.onStatusChanged === statusListener) {
            MirrorService.onStatusChanged = null
        }
    }

    private fun refreshStatus() {
        urlBoxText.text = viewerUrl
        val live = MirrorService.isRunning
        statusDot.setTextColor(Color.parseColor(if (live) "#4ADE80" else "#94A3B8"))
        statusBadgeText.text = if (live) "LIVE STREAMING" else "IDLE"
        detailStatusText.text = MirrorService.statusMessage
    }
}
