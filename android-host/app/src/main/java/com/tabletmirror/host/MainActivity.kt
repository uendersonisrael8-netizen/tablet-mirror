package com.tabletmirror.host

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    companion object {
        private const val REQUEST_CAPTURE_CONSENT = 1001
        private const val REQUEST_NOTIFICATION_PERMISSION = 1002
    }

    private lateinit var addressText: TextView
    private lateinit var statusText: TextView
    private lateinit var serverStatusText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var accessibilityButton: Button

    private var startRequestInFlight = false
    private var permissionDenied = false
    private var receiverRegistered = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateUi()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        addressText = findViewById(R.id.addressText)
        statusText = findViewById(R.id.statusText)
        serverStatusText = findViewById(R.id.serverStatusText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        accessibilityButton = findViewById(R.id.accessibilityButton)

        startButton.setOnClickListener { requestStart() }
        stopButton.setOnClickListener { stopTabletMode() }
        accessibilityButton.setOnClickListener { openAccessibilitySettings() }

        updateUi()

        // Início automático: ao abrir o app, já solicita o consentimento do MediaProjection.
        if (savedInstanceState == null && !TabletModeService.isRunning) {
            requestStart()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                IntentFilter(TabletModeService.ACTION_STATE_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        updateUi()
    }

    override fun onPause() {
        super.onPause()
        if (receiverRegistered) {
            unregisterReceiver(stateReceiver)
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Sair do app (Back/finish) encerra o modo tablet e restaura o celular.
        if (isFinishing && !isChangingConfigurations) {
            stopService(Intent(this, TabletModeService::class.java))
        }
    }

    private fun requestStart() {
        if (TabletModeService.isRunning || startRequestInFlight) return

        permissionDenied = false
        startRequestInFlight = true
        updateUi()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                REQUEST_NOTIFICATION_PERMISSION
            )
            return
        }

        launchCaptureConsent()
    }

    private fun launchCaptureConsent() {
        val projectionManager =
            getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(
            projectionManager.createScreenCaptureIntent(),
            REQUEST_CAPTURE_CONSENT
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATION_PERMISSION) {
            // Segue para o consentimento de captura mesmo que a notificação seja negada.
            launchCaptureConsent()
        }
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CAPTURE_CONSENT) return

        startRequestInFlight = false
        if (resultCode == RESULT_OK && data != null) {
            ContextCompat.startForegroundService(
                this,
                TabletModeService.startIntent(this, resultCode, data)
            )
        } else {
            permissionDenied = true
        }
        updateUi()
    }

    private fun stopTabletMode() {
        stopService(Intent(this, TabletModeService::class.java))
        updateUi()
    }

    private fun updateUi() {
        val running = TabletModeService.isRunning
        statusText.text = when {
            running -> getString(R.string.status_running)
            startRequestInFlight -> getString(R.string.status_waiting_permission)
            permissionDenied -> getString(R.string.status_permission_denied)
            else -> getString(R.string.status_stopped)
        }

        // Só considera o servidor ativo quando o ServerSocket está bound e aberto.
        val listening = MirrorTcpServer.isListening
        val activePort = MirrorTcpServer.activePort
        val serverError = MirrorTcpServer.lastError
        val ip = findLocalWifiIp()
        addressText.text = when {
            ip == null -> getString(R.string.address_unavailable)
            listening && activePort != 0 -> getString(R.string.address_format, ip, activePort)
            else -> getString(R.string.address_ip_only, ip)
        }

        serverStatusText.text = when {
            listening && activePort != 0 ->
                getString(R.string.server_status_active, activePort)
            serverError != null -> getString(R.string.server_status_failed, serverError)
            running -> getString(R.string.server_status_starting)
            else -> getString(R.string.server_status_stopped)
        }

        accessibilityButton.text = getString(
            if (RemoteTouchService.isEnabled(this)) {
                R.string.accessibility_button_enabled
            } else {
                R.string.accessibility_button_enable
            }
        )

        startButton.isEnabled = !running && !startRequestInFlight
        stopButton.isEnabled = running
    }

    private fun openAccessibilitySettings() {
        try {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(
                this,
                R.string.accessibility_settings_unavailable,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    /** Retorna o IPv4 local da rede Wi-Fi (ou hotspot), ou null se não houver rede local. */
    private fun findLocalWifiIp(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var fallback: String? = null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.inetAddresses) {
                    if (address !is Inet4Address) continue
                    if (address.isLoopbackAddress || !address.isSiteLocalAddress) continue
                    val ip = address.hostAddress ?: continue
                    val name = iface.name.lowercase()
                    if (name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("ap")) {
                        return ip
                    }
                    if (fallback == null) fallback = ip
                }
            }
            return fallback
        } catch (_: Exception) {
            return null
        }
    }
}
