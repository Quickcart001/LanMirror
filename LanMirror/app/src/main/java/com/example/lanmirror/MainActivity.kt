package com.example.lanmirror

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView

    private val projectionManager by lazy {
        getSystemService(MediaProjectionManager::class.java)
    }

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            try {
                MirrorService.statusMessage = "Starting mirror service..."
                val intent = Intent(this, MirrorService::class.java).apply {
                    putExtra(MirrorService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(MirrorService.EXTRA_DATA, data)
                }
                ContextCompat.startForegroundService(this, intent)
                refreshStatus()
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

        val padding = (16 * resources.displayMetrics.density).toInt()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }

        val startButton = Button(this).apply {
            text = "Start LAN Mirror (:8080)"
            setOnClickListener {
                captureLauncher.launch(projectionManager.createScreenCaptureIntent())
            }
        }

        val stopButton = Button(this).apply {
            text = "Stop LAN Mirror"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#C62828"))
            setOnClickListener {
                val stopIntent = Intent(this@MainActivity, MirrorService::class.java).apply {
                    action = MirrorService.ACTION_STOP
                }
                startService(stopIntent)
            }
        }

        val refreshButton = Button(this).apply {
            text = "Refresh IP & Status"
            setOnClickListener { refreshStatus() }
        }

        statusText = TextView(this).apply {
            textSize = 14f
            typeface = Typeface.MONOSPACE
            setPadding(0, padding, 0, 0)
            setTextIsSelectable(true)
        }

        container.addView(startButton)
        container.addView(stopButton)
        container.addView(refreshButton)
        container.addView(statusText)

        setContentView(ScrollView(this).apply { addView(container) })
        refreshStatus()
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
        val ips = getLocalIpv4Addresses()
        val ipLines = if (ips.isEmpty()) {
            "  (No local IPv4 found — turn on Wi-Fi or Hotspot)"
        } else {
            ips.joinToString("\n") { (iface, ip) -> "  http://$ip:8080  ($iface)" }
        }

        statusText.text = buildString {
            appendLine("=== STREAM URLS ===")
            appendLine(ipLines)
            appendLine()
            appendLine("=== STATUS / ERROR ===")
            appendLine(MirrorService.statusMessage)
        }
    }

    private fun getLocalIpv4Addresses(): List<Pair<String, String>> {
        val result = mutableListOf<Pair<String, String>>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        result.add(iface.name to host)
                    }
                }
            }
        } catch (e: Exception) {
            result.add("error" to (e.message ?: "unknown"))
        }
        return result
    }
}
