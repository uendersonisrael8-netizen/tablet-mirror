package com.tabletmirror.host

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.NetworkInterface

class MainActivity : Activity() {

    companion object {
        private const val TAG = "MainActivity"
        private const val REQUEST_CAPTURE_CONSENT = 1001
        private const val REQUEST_NOTIFICATION_PERMISSION = 1002
        private const val ROBLOX_PACKAGE = "com.roblox.client"
        private const val ROBLOX_DISPLAY_CHECK_ATTEMPTS = 5
        private const val ROBLOX_DISPLAY_CHECK_INTERVAL_MS = 1000L
        private const val PREF_ERROR_TITLE = "error_title"
        private const val PREF_ERROR_MESSAGE = "error_message"
        private const val PREF_ERROR_TIMESTAMP = "error_timestamp"
        private const val PREFS_NAME = "tablet_mirror_diagnostic"
    }

    private lateinit var addressText: TextView
    private lateinit var statusText: TextView
    private lateinit var serverStatusText: TextView
    private lateinit var touchStatusText: TextView
    private lateinit var shizukuStatusText: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var accessibilityButton: Button
    private lateinit var shizukuButton: Button
    private lateinit var launchRobloxButton: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private var robloxDisplayCheck: Runnable? = null

    private var startRequestInFlight = false
    private var permissionDenied = false
    private var receiverRegistered = false
    private var pendingRobloxLaunchAfterPermission = false

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            updateUi()
        }
    }

    private val shizukuListener: () -> Unit = {
        runOnUiThread {
            updateUi()
            if (ShizukuBridge.isReady && pendingRobloxLaunchAfterPermission) {
                pendingRobloxLaunchAfterPermission = false
                openRobloxOnTabletDisplay()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Instala handler global de exceções para capturar crashes não tratados
        // e mostrar diagnóstico ao usuário na próxima abertura do app.
        Thread.setDefaultUncaughtExceptionHandler { _, throwable ->
            saveCrashToPreferences(throwable)
            Log.e(TAG, "Exceção não tratada: ${throwable.message}", throwable)
            // Mostra o erro imediatamente se a activity estiver ativa
            runOnUiThread {
                showErrorDialog(throwable)
            }
        }

        setContentView(R.layout.activity_main)

        addressText = findViewById(R.id.addressText)
        statusText = findViewById(R.id.statusText)
        serverStatusText = findViewById(R.id.serverStatusText)
        touchStatusText = findViewById(R.id.touchStatusText)
        shizukuStatusText = findViewById(R.id.shizukuStatusText)
        startButton = findViewById(R.id.startButton)
        stopButton = findViewById(R.id.stopButton)
        accessibilityButton = findViewById(R.id.accessibilityButton)
        shizukuButton = findViewById(R.id.shizukuButton)
        launchRobloxButton = findViewById(R.id.launchRobloxButton)

        startButton.setOnClickListener { requestStart() }
        stopButton.setOnClickListener { stopTabletMode() }
        accessibilityButton.setOnClickListener { openAccessibilitySettings() }
        shizukuButton.setOnClickListener { onShizukuButtonClick() }
        launchRobloxButton.setOnClickListener { openRobloxOnTabletDisplay() }

        updateUi()

        // Exibe qualquer erro salvo previamente (diagnóstico de crash anterior)
        showSavedErrorDialog()

        // Início automático: ao abrir o app, já solicita o consentimento do MediaProjection.
        if (savedInstanceState == null && !TabletModeService.isRunning) {
            requestStart()
        }
    }

    override fun onResume() {
        super.onResume()
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(TabletModeService.ACTION_STATE_CHANGED)
                addAction(RemoteTouchService.ACTION_TOUCH_SERVICE_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(
                this,
                stateReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiverRegistered = true
        }
        ShizukuBridge.addListener(shizukuListener)
        ShizukuBridge.refreshState()
        // Se a permissão foi concedida enquanto o diálogo do Shizuku estava na
        // frente (Activity pausada), retoma o lançamento pendente do Roblox.
        if (ShizukuBridge.isReady && pendingRobloxLaunchAfterPermission) {
            pendingRobloxLaunchAfterPermission = false
            openRobloxOnTabletDisplay()
        }
        updateUi()
    }

    override fun onPause() {
        super.onPause()
        ShizukuBridge.removeListener(shizukuListener)
        if (receiverRegistered) {
            unregisterReceiver(stateReceiver)
            receiverRegistered = false
        }
    }

    override fun onDestroy() {
        robloxDisplayCheck?.let { mainHandler.removeCallbacks(it) }
        robloxDisplayCheck = null
        pendingRobloxLaunchAfterPermission = false
        super.onDestroy()
        // Sair do app (Back/finish) encerra o modo tablet e restaura o celular.
        if (isFinishing && !isChangingConfigurations) {
            stopService(Intent(this, TabletModeService::class.java))
        }
    }

    private fun requestStart() {
        try {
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
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao iniciar modo tablet: ${e.message}", e)
            showErrorDialog("Erro ao iniciar modo tablet", e.message ?: e.toString())
            startRequestInFlight = false
            updateUi()
        }
    }

    private fun launchCaptureConsent() {
        try {
            val projectionManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(
                projectionManager.createScreenCaptureIntent(),
                REQUEST_CAPTURE_CONSENT
            )
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao solicitar captura de tela: ${e.message}", e)
            showErrorDialog("Erro ao solicitar captura de tela", e.message ?: e.toString())
            startRequestInFlight = false
            updateUi()
        }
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
        try {
            if (resultCode == RESULT_OK && data != null) {
                ContextCompat.startForegroundService(
                    this,
                    TabletModeService.startIntent(this, resultCode, data)
                )
            } else {
                permissionDenied = true
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao iniciar serviço de captura: ${e.message}", e)
            saveCrashToPreferences(e)
            showErrorDialog("Erro ao iniciar serviço de captura", e.message ?: e.toString())
            permissionDenied = true
        }
        updateUi()
    }

    private fun stopTabletMode() {
        try {
            stopService(Intent(this, TabletModeService::class.java))
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao parar modo tablet: ${e.message}", e)
            showErrorDialog("Erro ao parar modo tablet", e.message ?: e.toString())
        }
        updateUi()
    }

    private fun updateUi() {
        val running = TabletModeService.isRunning
        val stopReason = TabletModeService.lastStopReason
        statusText.text = when {
            running -> getString(R.string.status_running)
            startRequestInFlight -> getString(R.string.status_waiting_permission)
            permissionDenied -> getString(R.string.status_permission_denied)
            stopReason != null -> getString(R.string.status_stopped_reason, stopReason)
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
            stopReason != null -> getString(R.string.server_status_stopped_reason, stopReason)
            else -> getString(R.string.server_status_stopped)
        }

        val touchActive = RemoteTouchService.isActive
        val touchEnabled = RemoteTouchService.isEnabled(this)
        touchStatusText.text = when {
            touchActive -> getString(R.string.touch_service_active)
            touchEnabled -> getString(R.string.touch_service_waiting)
            else -> getString(R.string.touch_service_inactive)
        }
        touchStatusText.setTextColor(
            Color.parseColor(
                when {
                    touchActive -> "#4ADE80"
                    touchEnabled -> "#FBBF24"
                    else -> "#F87171"
                }
            )
        )

        accessibilityButton.text = getString(
            if (touchEnabled) {
                R.string.accessibility_button_enabled
            } else {
                R.string.accessibility_button_enable
            }
        )

        val shizukuState = ShizukuBridge.state
        shizukuStatusText.text = getString(
            when (shizukuState) {
                ShizukuBridge.State.READY -> R.string.shizuku_status_ready
                ShizukuBridge.State.PERMISSION_REQUIRED -> R.string.shizuku_status_permission
                ShizukuBridge.State.NOT_RUNNING -> R.string.shizuku_status_not_running
            }
        )
        shizukuStatusText.setTextColor(
            Color.parseColor(
                when (shizukuState) {
                    ShizukuBridge.State.READY -> "#4ADE80"
                    ShizukuBridge.State.PERMISSION_REQUIRED -> "#FBBF24"
                    ShizukuBridge.State.NOT_RUNNING -> "#F87171"
                }
            )
        )
        shizukuButton.text = getString(
            when (shizukuState) {
                ShizukuBridge.State.READY -> R.string.shizuku_button_ready
                ShizukuBridge.State.PERMISSION_REQUIRED -> R.string.shizuku_button_request
                ShizukuBridge.State.NOT_RUNNING -> R.string.shizuku_button_check
            }
        )

        startButton.isEnabled = !running && !startRequestInFlight
        stopButton.isEnabled = running
    }

    private fun onShizukuButtonClick() {
        try {
            ShizukuBridge.refreshState()
            when (ShizukuBridge.state) {
                ShizukuBridge.State.READY -> {
                    Toast.makeText(this, R.string.shizuku_ready_toast, Toast.LENGTH_SHORT).show()
                }
                ShizukuBridge.State.PERMISSION_REQUIRED -> {
                    if (ShizukuBridge.requestPermission()) {
                        Toast.makeText(
                            this,
                            R.string.shizuku_permission_requested_toast,
                            Toast.LENGTH_SHORT
                        ).show()
                    } else {
                        Toast.makeText(
                            this,
                            R.string.shizuku_request_failed_toast,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
                ShizukuBridge.State.NOT_RUNNING -> {
                    Toast.makeText(this, R.string.shizuku_not_running_toast, Toast.LENGTH_LONG).show()
                    try {
                        packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")?.let {
                            startActivity(it)
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro no botão Shizuku: ${e.message}", e)
            showErrorDialog("Erro no Shizuku", e.message ?: e.toString())
        }
        updateUi()
    }

    /**
     * Abre o Roblox no display virtual 1024x768. Se o Shizuku estiver ativo e
     * com permissão, lança via binder (IActivityTaskManager) no display virtual;
     * caso contrário, tenta o launch comum e cai no espelhamento ajustado.
     */
    private fun openRobloxOnTabletDisplay() {
        try {
            if (!TabletModeService.isRunning) {
                Toast.makeText(this, R.string.tablet_mode_required, Toast.LENGTH_SHORT).show()
                return
            }

            if (ShizukuBridge.isReady) {
                launchRobloxViaShizuku()
                return
            }

            if (ShizukuBridge.state == ShizukuBridge.State.PERMISSION_REQUIRED) {
                pendingRobloxLaunchAfterPermission = true
                if (ShizukuBridge.requestPermission()) {
                    Toast.makeText(
                        this,
                        R.string.shizuku_permission_requested_toast,
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    pendingRobloxLaunchAfterPermission = false
                    Toast.makeText(
                        this,
                        R.string.shizuku_request_failed_toast,
                        Toast.LENGTH_LONG
                    ).show()
                    openRobloxFallback()
                }
                return
            }

            openRobloxFallback()
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao abrir Roblox: ${e.message}", e)
            showErrorDialog("Erro ao abrir Roblox", e.message ?: e.toString())
        }
    }

    /** Lança o Roblox no display virtual usando o privilégio do Shizuku. */
    private fun launchRobloxViaShizuku() {
        try {
            // Garante PUBLIC | OWN_CONTENT_ONLY (sai do espelhamento, se ativo) antes de lançar.
            TabletModeService.requestOwnDisplay { displayId ->
                if (displayId <= 0) {
                    Log.w(TAG, "Display virtual indisponível para o Shizuku; usando fallback")
                    openRobloxFallback()
                    return@requestOwnDisplay
                }
                Toast.makeText(this, R.string.roblox_launching_shizuku, Toast.LENGTH_SHORT).show()
                Thread({
                    val error = ShizukuBridge.launchRobloxOnDisplay(applicationContext, displayId)
                    mainHandler.post {
                        if (isFinishing || isDestroyed) return@post
                        if (error == null) {
                            scheduleRobloxDisplayCheck(displayId)
                        } else {
                            Log.w(TAG, "Shizuku falhou ao abrir Roblox: $error")
                            Toast.makeText(
                                this,
                                getString(R.string.roblox_shizuku_failed_fallback, error),
                                Toast.LENGTH_LONG
                            ).show()
                            openRobloxFallback()
                        }
                    }
                }, "RobloxShizukuLaunch").start()
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao lançar Roblox via Shizuku: ${e.message}", e)
            showErrorDialog("Erro ao lançar Roblox", e.message ?: e.toString())
            openRobloxFallback()
        }
    }

    /** Fallback: launch comum no display virtual ou espelhamento ajustado. */
    private fun openRobloxFallback() {
        try {
            val launchIntent = packageManager.getLaunchIntentForPackage(ROBLOX_PACKAGE)
            if (launchIntent == null) {
                Toast.makeText(this, R.string.roblox_not_installed, Toast.LENGTH_LONG).show()
                return
            }
            launchIntent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            )

            val displayId = TabletModeService.virtualDisplayId
            if (TabletModeService.isMirroringMainDisplay || displayId <= 0) {
                // Fallback: Roblox será exibido na tela principal espelhada/ajustada.
                try {
                    startActivity(launchIntent)
                    Toast.makeText(this, R.string.roblox_launching, Toast.LENGTH_SHORT).show()
                } catch (e: Exception) {
                    Log.w(TAG, "Falha ao abrir Roblox na tela padrão", e)
                    Toast.makeText(
                        this,
                        getString(R.string.roblox_launch_failed, e.message ?: e.toString()),
                        Toast.LENGTH_LONG
                    ).show()
                }
                return
            }

            try {
                val options = ActivityOptions.makeBasic()
                options.setLaunchDisplayId(displayId)
                startActivity(launchIntent, options.toBundle())
                Toast.makeText(this, R.string.roblox_launching, Toast.LENGTH_SHORT).show()
                scheduleRobloxDisplayCheck(displayId)
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao abrir Roblox no display virtual $displayId", e)
                Toast.makeText(
                    this,
                    getString(R.string.roblox_launch_failed, e.message ?: e.toString()),
                    Toast.LENGTH_LONG
                ).show()
                // Fallback: abre na tela padrão e pede ao serviço o espelhamento ajustado.
                try {
                    startActivity(launchIntent)
                    TabletModeService.requestMirrorFallback(this)
                } catch (e2: Exception) {
                    Log.e(TAG, "Falha no fallback de abertura do Roblox", e2)
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao abrir Roblox: ${e.message}", e)
            showErrorDialog("Erro ao abrir Roblox", e.message ?: e.toString())
        }
    }

    /**
     * Em Android stock o sistema pode redirecionar o launch para o display padrão
     * sem lançar exceção. Verifica em qual display a janela do Roblox apareceu;
     * se não foi no display virtual, ativa o fallback de espelhamento ajustado.
     */
    private fun scheduleRobloxDisplayCheck(expectedDisplayId: Int) {
        try {
            robloxDisplayCheck?.let { mainHandler.removeCallbacks(it) }
            var attempts = 0
            val check = object : Runnable {
                override fun run() {
                    robloxDisplayCheck = null
                    try {
                        val touchService = RemoteTouchService.instance
                        if (touchService == null) {
                            Log.w(TAG, "Roblox display check ignorado: RemoteTouchService inativo")
                            return
                        }
                        val actualDisplay = touchService.findDisplayForPackage(ROBLOX_PACKAGE)
                        if (actualDisplay != null) {
                            if (actualDisplay != expectedDisplayId) {
                                Log.w(
                                    TAG,
                                    "Roblox abriu no display $actualDisplay (esperado $expectedDisplayId); " +
                                        "ativando fallback de espelhamento"
                                )
                                Toast.makeText(
                                    this@MainActivity,
                                    R.string.roblox_launch_fallback,
                                    Toast.LENGTH_LONG
                                ).show()
                                TabletModeService.requestMirrorFallback(this@MainActivity)
                            }
                            return
                        }
                        attempts++
                        if (attempts < ROBLOX_DISPLAY_CHECK_ATTEMPTS) {
                            robloxDisplayCheck = this
                            mainHandler.postDelayed(this, ROBLOX_DISPLAY_CHECK_INTERVAL_MS)
                        }
                    } catch (e: Throwable) {
                        Log.e(TAG, "Erro no check de display do Roblox: ${e.message}", e)
                    }
                }
            }
            robloxDisplayCheck = check
            mainHandler.postDelayed(check, ROBLOX_DISPLAY_CHECK_INTERVAL_MS)
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao agendar check de display do Roblox: ${e.message}", e)
        }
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

    /** Exibe um dialog de erro para o usuário (em vez de travar o app). */
    private fun showErrorDialog(title: String, message: String) {
        try {
            AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("OK") { _, _ ->
                    // Apenas fecha o dialog
                }
                .setCancelable(false)
                .show()
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao exibir dialog de erro: ${e.message}", e)
            Toast.makeText(this, "$title: $message", Toast.LENGTH_LONG).show()
        }
    }

    /** Exibe um dialog de erro baseado em uma exceção Throwable. */
    private fun showErrorDialog(throwable: Throwable) {
        val stackTrace = Log.getStackTraceString(throwable)
        showErrorDialog(
            "Erro no aplicativo",
            "${throwable.message}\n\n${stackTrace.take(2000)}"
        )
    }

    /** Salva um erro de crash nas SharedPreferences para exibição posterior. */
    private fun saveCrashToPreferences(throwable: Throwable) {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(PREF_ERROR_TITLE, throwable.javaClass.simpleName)
                .putString(PREF_ERROR_MESSAGE, throwable.message ?: throwable.toString())
                .putString(PREF_ERROR_TIMESTAMP, Log.getStackTraceString(throwable))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao salvar crash nas preferências: ${e.message}", e)
        }
    }

    /** Mostra o diálogo de erro salvo anteriormente (se houver) e limpa as preferências. */
    private fun showSavedErrorDialog() {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val errorTitle = prefs.getString(PREF_ERROR_TITLE, null)
            val errorMessage = prefs.getString(PREF_ERROR_MESSAGE, null)
            val errorStack = prefs.getString(PREF_ERROR_TIMESTAMP, null)

            if (errorTitle != null && errorMessage != null) {
                // Limpa as preferências para não mostrar novamente
                prefs.edit()
                    .remove(PREF_ERROR_TITLE)
                    .remove(PREF_ERROR_MESSAGE)
                    .remove(PREF_ERROR_TIMESTAMP)
                    .apply()

                val fullMessage = if (errorStack != null) {
                    "$errorMessage\n\nStack trace:\n${errorStack.take(3000)}"
                } else {
                    errorMessage
                }

                runOnUiThread {
                    showErrorDialog("Erro no aplicativo ($errorTitle)", fullMessage)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao mostrar erro salvo: ${e.message}", e)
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
