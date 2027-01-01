package com.tabletmirror.host

import android.annotation.SuppressLint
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
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.Surface
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference

/**
 * ForegroundService do modo tablet.
 *
 * Responsabilidades:
 *  - Criar e gerenciar o VirtualDisplay 1024x768 @ 160 dpi (proporção 4:3);
 *  - Capturar frames em tempo real com MediaCodec H.264 @ 60 FPS (hardware encoding)
 *    com fallback JPEG via Bitmap.compress;
 *  - Bitrate dinâmico 6-10 Mbps (adaptativo à latência de rede via USB);
 *  - Perfil H.264 Baseline @ Level 3.1 para compatibilidade total com iOS 7 / iPad 1;
 *  - Manter CPU e VirtualDisplay ativos com PARTIAL_WAKE_LOCK mesmo com a tela apagada;
 *  - Liberar todos os recursos ao parar, restaurando o comportamento normal do celular.
 */
class TabletModeService : Service() {

    companion object {
        private const val TAG = "TabletModeService"

        const val ACTION_START = "com.tabletmirror.host.action.START"
        const val ACTION_STOP = "com.tabletmirror.host.action.STOP"
        const val ACTION_MIRROR_FALLBACK = "com.tabletmirror.host.action.MIRROR_FALLBACK"
        const val ACTION_STATE_CHANGED = "com.tabletmirror.host.action.STATE_CHANGED"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_RUNNING = "extra_running"

        const val VIRTUAL_DISPLAY_NAME = "TabletModeVirtualDisplay"
        const val VIRTUAL_DISPLAY_WIDTH = 800
        const val VIRTUAL_DISPLAY_HEIGHT = 600
        const val VIRTUAL_DISPLAY_DPI = 160

        /** Configurações de 45 FPS para o encoder de vídeo (otimizado para iPad 1 / A4 / 256 MB). */
        const val TARGET_FPS = 45
        const val FRAME_INTERVAL_NANOS = 1_000_000_000L / TARGET_FPS

        // Configurações de bitrate CBR fixo 2.5 Mbps para Wi-Fi (otimizado para iPad 1 / 256 MB).
        const val BITRATE_DEFAULT_BPS = 2_500_000

        // Configurações do MediaCodec H.264 Baseline @ Level 3.1 (compatível iOS 7 / iPad 1).
        const val MIME_TYPE_VIDEO = "video/avc"
        const val MEDIACODEC_PROFILE = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        const val MEDIACODEC_LEVEL = MediaCodecInfo.CodecProfileLevel.AVCLevel31

        // Chaves para salvar erros de crash nas SharedPreferences (diagnóstico visual)
        const val PREFS_ERROR = "tablet_mode_error"
        const val PREF_ERROR_TITLE = "error_title"
        const val PREF_ERROR_MESSAGE = "error_message"
        const val PREF_ERROR_STACK = "error_stack"

        // Qualidade JPEG adaptativa (fallback para JPEG via Bitmap.compress).
        const val JPEG_QUALITY_DEFAULT = 55
        const val JPEG_QUALITY_MIN = 35
        const val JPEG_QUALITY_MAX = 70

        @Volatile
        var jpegQuality: Int = JPEG_QUALITY_DEFAULT

        @Volatile
        var videoBitrateBps: Int = BITRATE_DEFAULT_BPS

        // WifiLock para modo turbo Wi-Fi (evita economia de energia na antena).
        private var wifiLock: WifiManager.WifiLock? = null

        /** Ajusta qualidade JPEG de forma adaptativa (chamado pelo servidor TCP conforme latência de envio).
         *  O bitrate é fixo em CBR (2.5 Mbps) para evitar picos no Wi-Fi. */
        fun reportSendLatencyMs(latencyMs: Long) {
            val currentJpeg = jpegQuality
            val nextJpeg = when {
                latencyMs > 180L -> (currentJpeg - 10).coerceAtLeast(JPEG_QUALITY_MIN)
                latencyMs > 100L -> (currentJpeg - 5).coerceAtLeast(JPEG_QUALITY_MIN)
                latencyMs < 35L -> (currentJpeg + 5).coerceAtMost(JPEG_QUALITY_MAX)
                else -> currentJpeg
            }
            if (nextJpeg != currentJpeg) {
                jpegQuality = nextJpeg
                Log.i(TAG, "Qualidade JPEG adaptativa: $currentJpeg -> $nextJpeg (send ms: $latencyMs)")
            }
        }

        private const val NOTIFICATION_CHANNEL_ID = "tablet_mode_service"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "TabletMirror:TabletModeWakeLock"

        /** Indica se o VirtualDisplay está ativo. */
        @Volatile
        var isRunning: Boolean = false
            internal set

        /** Motivo do ultimo encerramento anormal (null = parada limpa/manual). */
        @Volatile
        var lastStopReason: String? = null
            internal set

        /** ID do display lógico do VirtualDisplay ativo (0 quando inativo). */
        @Volatile
        var virtualDisplayId: Int = 0
            internal set

        /**
         * True quando o VirtualDisplay está espelhando a tela principal (fallback
         * usado quando o sistema não deixa lançar o Roblox no display virtual).
         * Nesse modo o frame é recortado/redimensionado para preencher 1024x768
         * e os toques são mapeados para o display padrão.
         */
        @Volatile
        var isMirroringMainDisplay: Boolean = false
            internal set

        /**
         * Callback opcional chamado a cada frame codificado (H.264 ou JPEG fallback).
         * Será usado pela transmissão de rede nas próximas etapas.
         */
        @Volatile
        var frameListener: ((ByteArray) -> Unit)? = null

        private val latestFrame = AtomicReference<ByteArray?>(null)

        /** Último frame capturado em JPEG, ou null se nenhum frame foi capturado ainda. */
        fun latestFrameBytes(): ByteArray? = latestFrame.get()

        /** Armazena um novo frame (substitui qualquer frame anterior ainda não enviado). */
        fun setLatestFrame(frame: ByteArray?) {
            latestFrame.set(frame)
        }

        /** Monta o Intent de início com o resultado do consentimento do MediaProjection. */
        fun startIntent(context: Context, resultCode: Int, resultData: Intent): Intent =
            Intent(context, TabletModeService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, resultData)
            }

        /** Monta o Intent de parada do serviço. */
        fun stopIntent(context: Context): Intent =
            Intent(context, TabletModeService::class.java).apply {
                action = ACTION_STOP
            }

        @Volatile
        private var serviceInstance: TabletModeService? = null

        /** Pede ao serviço que recrie o VirtualDisplay espelhando a tela principal. */
        fun requestMirrorFallback(context: Context) {
            val service = serviceInstance
            if (service == null) {
                Log.w(TAG, "Fallback de espelhamento ignorado: serviço não está ativo")
                return
            }
            Handler(Looper.getMainLooper()).post {
                if (isRunning && !isMirroringMainDisplay) {
                    service.switchToMirrorDisplay()
                }
            }
        }

        /**
         * Garante que o VirtualDisplay está em modo OWN_CONTENT_ONLY (conteúdo
         * próprio, necessário para lançar o Roblox via Shizuku) e entrega o
         * displayId atual em [onReady] (0 se o serviço não estiver ativo ou a
         * troca tiver falhado).
         */
        fun requestOwnDisplay(onReady: (Int) -> Unit) {
            val service = serviceInstance
            if (service == null || !isRunning) {
                onReady(0)
                return
            }
            Handler(Looper.getMainLooper()).post {
                if (!isRunning) {
                    onReady(0)
                    return@post
                }
                if (isMirroringMainDisplay) {
                    service.switchToOwnDisplay()
                }
                val displayId = if (isRunning && !isMirroringMainDisplay) virtualDisplayId else 0
                onReady(displayId)
            }
        }
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tcpServer: MirrorTcpServer? = null

    // MediaCodec H.264 encoder para 60 FPS hardware encoding.
    private var mediaCodec: MediaCodec? = null
    private var codecOutputBufferInfo: MediaCodec.BufferInfo? = null
    private var mediaCodecThread: HandlerThread? = null
    private var mediaCodecHandler: Handler? = null

    /**
     * Aplica o override de display (wm size 1200x1600 + wm density 320) via Shizuku
     * assim que o Shizuku ficar pronto enquanto o Modo Tablet estiver ativo (ex.: o
     * usuário concede a permissão depois de iniciar o modo).
     */
    private val shizukuStateListener: () -> Unit = {
        if (isRunning && ShizukuBridge.isReady) {
            ShizukuBridge.applyTabletDisplayOverride()
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            val reason = "MediaProjection encerrado pelo sistema"
            Log.i(TAG, reason)
            lastStopReason = reason
            stopSelf()
        }
    }

    private val imageListener = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        var rawBitmap: Bitmap? = null
        var outputBitmap: Bitmap? = null
        try {
            rawBitmap = imageToBitmap(image)
            // No modo de espelhamento da tela principal, recorta as bordas pretas
            // e redimensiona o conteúdo para preencher 1024x768 por completo.
            outputBitmap = if (isMirroringMainDisplay) {
                fitMirrorFrameToTablet(rawBitmap!!)
            } else {
                rawBitmap
            }
            val out = ByteArrayOutputStream(64 * 1024)
            if (outputBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) {
                val jpeg = out.toByteArray()
                latestFrame.set(jpeg)
                frameListener?.invoke(jpeg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao converter frame para JPEG", e)
        } finally {
            if (outputBitmap != null && outputBitmap !== rawBitmap) {
                outputBitmap.recycle()
            }
            rawBitmap?.recycle()
            image.close()
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceInstance = this
        createNotificationChannel()
        acquireWakeLock()
        ShizukuBridge.addListener(shizukuStateListener)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            if (intent == null) {
                stopSelf()
                START_NOT_STICKY
            } else {
                when (intent.action) {
                    ACTION_STOP -> {
                        lastStopReason = null // parada manual
                        stopSelf()
                        START_NOT_STICKY
                    }
                    ACTION_MIRROR_FALLBACK -> {
                        if (isRunning && !isMirroringMainDisplay) {
                            switchToMirrorDisplay()
                        }
                        START_NOT_STICKY
                    }
                    ACTION_START -> {
                        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                        val resultData: Intent? =
                            IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)

                        if (resultCode != Activity.RESULT_OK || resultData == null) {
                            val reason = "Permiss?o de captura de tela negada ou cancelada"
                            Log.w(TAG, reason)
                            lastStopReason = reason
                            stopSelf()
                            START_NOT_STICKY
                        } else {
                            lastStopReason = null
                            // Android 14+: só entra em foreground com tipo mediaProjection depois de
                            // receber resultCode/data válidos, e ANTES de getMediaProjection().
                            startForegroundWithNotification()

                            if (!isRunning) {
                                startProjection(resultCode, resultData)
                            }
                            START_NOT_STICKY
                        }
                    }
                    else -> {
                        stopSelf()
                        START_NOT_STICKY
                    }
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Erro ao iniciar serviço de voz: ${e.message}", e)
            saveCrashToPreferences(e)
            // Tenta mostrar erro na UI se houver activity ativa
            Handler(Looper.getMainLooper()).post {
                Toast.makeText(
                    this,
                    "Erro ao iniciar serviço: ${e.message}",
                    Toast.LENGTH_LONG
                ).show()
            }
            stopSelf()
            START_NOT_STICKY
        }
    }

    /** Salva um erro de crash nas SharedPreferences para exibição posterior na MainActivity. */
    private fun saveCrashToPreferences(throwable: Throwable) {
        try {
            val prefs = getSharedPreferences(PREFS_ERROR, Context.MODE_PRIVATE)
            prefs.edit()
                .putString(PREF_ERROR_TITLE, throwable.javaClass.simpleName)
                .putString(PREF_ERROR_MESSAGE, throwable.message ?: throwable.toString())
                .putString(PREF_ERROR_STACK, Log.getStackTraceString(throwable))
                .apply()
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao salvar crash nas preferências: ${e.message}", e)
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Mant?m o servi?o ativo aguardando reconex?o do iPad.
        // A parada s? acontece pelo bot?o "Parar modo tablet".
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        ShizukuBridge.removeListener(shizukuStateListener)
        cleanup()
        if (serviceInstance === this) {
            serviceInstance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startProjection(resultCode: Int, resultData: Intent) {
        try {
            val projectionManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                val reason = "MediaProjection retornou null (token inv?lido/expirado)"
                Log.e(TAG, reason)
                lastStopReason = reason
                saveCrashToPreferences(IllegalStateException(reason))
                cleanupPartial()
                broadcastState()
                return
            }
            mediaProjection = projection

            // Android 14+: o callback precisa ser registrado antes de createVirtualDisplay().
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            // Força a proporção 4:3 de tablet no display padrão via Shizuku (wm size
            // 1200x1600 + wm density 320) para que o que o MediaProjection espelha não
            // tenha a proporção estreita da tela física. Aplicado ANTES de criar o
            // VirtualDisplay e iniciar a captura, para a transmissão não cair ao ativar.
            // Se o Shizuku ainda não estiver pronto, o listener shizukuStateListener
            // aplica quando a permissão vier.
            if (ShizukuBridge.isReady) {
                ShizukuBridge.applyTabletDisplayOverride()
            } else {
                Log.i(TAG, "Override de display adiado: Shizuku não está pronto (${ShizukuBridge.state})")
            }

            val thread = HandlerThread("TabletModeCapture").apply { start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            captureHandler = handler

            val width = VIRTUAL_DISPLAY_WIDTH
            val height = VIRTUAL_DISPLAY_HEIGHT

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
            imageReader = reader
            reader.setOnImageAvailableListener(imageListener, handler)

            // OWN_CONTENT_ONLY + PUBLIC: o VirtualDisplay tem conteúdo próprio
            // (Roblox lançado nele via ActivityOptions.setLaunchDisplayId) em vez de
            // espelhar a tela estreita do celular. PUBLIC é necessário para que o
            // AccessibilityService injete gestos neste display.
            val displayFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            val display = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                width,
                height,
                VIRTUAL_DISPLAY_DPI,
                displayFlags,
                reader.surface,
                null,
                handler
            )
            if (display == null) {
                throw IllegalStateException("createVirtualDisplay retornou null")
            }
            virtualDisplay = display
            virtualDisplayId = display.display?.displayId ?: 0
            isMirroringMainDisplay = false

            // Inicializa MediaCodec H.264 Baseline @ Level 3.1 para 45 FPS hardware encoding.
            // Perfil Baseline @ Level 3.1 garante compatibilidade com iOS 7 / iPad 1.
            // Tenta primeiro 45 FPS @ 800x600; se falhar, cai para 30 FPS @ resolução real da tela.
            var encoderStarted = false
            var currentWidth = width
            var currentHeight = height
            var currentFps = TARGET_FPS
            var inputSurface: Surface? = null

            try {
                // Primeira tentativa: 45 FPS @ 800x600
                val result = initMediaCodec(currentWidth, currentHeight, currentFps, videoBitrateBps)
                mediaCodec = result.first
                inputSurface = result.second
                encoderStarted = true
                Log.i(TAG, "MediaCodec H.264 encoder iniciado: ${currentWidth}x${currentHeight} @ ${currentFps} FPS, ${videoBitrateBps / 1_000_000} Mbps, Baseline L3.1")
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao iniciar MediaCodec @ ${currentWidth}x${currentHeight} ${currentFps} FPS: ${e.message}")
                // Segunda tentativa: 30 FPS @ 800x600
                try {
                    currentFps = 30
                    val result = initMediaCodec(currentWidth, currentHeight, currentFps, videoBitrateBps)
                    mediaCodec = result.first
                    inputSurface = result.second
                    encoderStarted = true
                    Log.i(TAG, "MediaCodec H.264 encoder iniciado (fallback FPS): ${currentWidth}x${currentHeight} @ ${currentFps} FPS, ${videoBitrateBps / 1_000_000} Mbps, Baseline L3.1")
                } catch (e2: Exception) {
                    Log.w(TAG, "Falha ao iniciar MediaCodec @ ${currentWidth}x${currentHeight} 30 FPS: ${e2.message}")
                    // Terceira tentativa: resolução real da tela @ 30 FPS
                    try {
                        val display = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                        val realDisplay = display.getDisplay(Display.DEFAULT_DISPLAY)
                        if (realDisplay != null) {
                            val realSize = Point()
                            realDisplay.getRealSize(realSize)
                            currentWidth = realSize.x
                            currentHeight = realSize.y
                            currentFps = 30
                            val result = initMediaCodec(currentWidth, currentHeight, currentFps, videoBitrateBps)
                            mediaCodec = result.first
                            inputSurface = result.second
                            encoderStarted = true
                            Log.i(TAG, "MediaCodec H.264 encoder iniciado (fallback resolução): ${currentWidth}x${currentHeight} @ ${currentFps} FPS, ${videoBitrateBps / 1_000_000} Mbps, Baseline L3.1")
                        } else {
                            throw Exception("Não foi possível obter display real")
                        }
                    } catch (e3: Exception) {
                        Log.e(TAG, "Falha ao iniciar MediaCodec em qualquer resolução/FPS: ${e3.message}")
                        // Salva erro para exibição na MainActivity
                        saveCrashToPreferences(e3)
                        // Mostra erro na tela via Handler + Toast
                        Handler(Looper.getMainLooper()).post {
                            Toast.makeText(
                                this@TabletModeService,
                                "Erro ao iniciar codificador de vídeo: ${e3.message}\nVerifique se o dispositivo suporta H.264 ${width}x${height} ${TARGET_FPS} FPS.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        mediaCodec?.let { it.release(); mediaCodec = null }
                    }
                }
            }

            // Se o encoder foi iniciado com sucesso, configura a thread de drenagem e substitui o VirtualDisplay
            if (encoderStarted && mediaCodec != null && inputSurface != null) {
                val codecThread = HandlerThread("TabletModeMediaCodec").apply { start() }
                mediaCodecThread = codecThread
                mediaCodecHandler = Handler(codecThread.looper)
                codecOutputBufferInfo = MediaCodec.BufferInfo()
                mediaCodecHandler!!.post { drainEncoderLoop() }

                // Substitui o reader.surface pelo inputSurface do MediaCodec.
                virtualDisplay?.release()
                val display2 = projection.createVirtualDisplay(
                    VIRTUAL_DISPLAY_NAME,
                    currentWidth,
                    currentHeight,
                    VIRTUAL_DISPLAY_DPI,
                    displayFlags,
                    inputSurface,
                    null,
                    handler
                )
                if (display2 == null) {
                    throw IllegalStateException("createVirtualDisplay com inputSurface retornou null")
                }
                virtualDisplay = display2
                virtualDisplayId = display2.display?.displayId ?: 0
            } else {
                // Fallback: sem MediaCodec, mantém o VirtualDisplay com ImageReader (JPEG).
                // Isso evita parar o modo tablet quando o codec H.264 não está disponível.
                Log.w(TAG, "MediaCodec indisponível; usando captura JPEG via ImageReader")
                // NOTA: lastStopReason continua null indicando que o serviço está ativo com fallback JPEG
            }

            // O servidor TCP (vídeo H.264/JPEG + comandos de toque) sobe junto com o VirtualDisplay.
            tcpServer = MirrorTcpServer(onStateChanged = { broadcastState() }).also { it.start() }

            isRunning = true
            broadcastState()
            val virtualSwDp = minOf(width, height) * 160 / VIRTUAL_DISPLAY_DPI
            Log.i(
                TAG,
                "VirtualDisplay ${width}x${height} @ ${VIRTUAL_DISPLAY_DPI}dpi criado " +
                    "(displayId=$virtualDisplayId, sw=${virtualSwDp}dp, tablet=${virtualSwDp >= 600}, " +
                    "flags=PUBLIC|OWN_CONTENT_ONLY)."
            )
        } catch (e: Exception) {
            val reason = "Falha ao iniciar modo tablet: ${e.message ?: e.javaClass.simpleName}"
            Log.e(TAG, reason, e)
            lastStopReason = reason
            saveCrashToPreferences(e)
            cleanupPartial()
            broadcastState()
        }
    }

    /**
     * Recria o VirtualDisplay com AUTO_MIRROR para o fallback em que o Roblox
     * acaba abrindo na tela principal (ex.: Android stock bloqueando o launch em
     * display virtual). O frame passa a ser recortado/redimensionado no
     * imageListener e os toques s?o mapeados para o display padr?o.
     */
    private fun switchToMirrorDisplay() {
        val projection = mediaProjection ?: return
        val reader = imageReader ?: return
        val handler = captureHandler ?: return
        try {
            // Solta os dedos no display antigo antes de destruí-lo.
            ShizukuInputInjector.releaseAllBlocking()
            RemoteTouchService.instance?.releaseAllTouches()
            virtualDisplay?.release()
            virtualDisplay = null

            val display = projection.createVirtualDisplay(
                "$VIRTUAL_DISPLAY_NAME-Mirror",
                VIRTUAL_DISPLAY_WIDTH,
                VIRTUAL_DISPLAY_HEIGHT,
                VIRTUAL_DISPLAY_DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
            if (display == null) {
                Log.e(TAG, "Fallback de espelhamento retornou VirtualDisplay null")
                return
            }
            virtualDisplay = display
            virtualDisplayId = display.display?.displayId ?: 0
            isMirroringMainDisplay = true
            broadcastState()
            Log.i(
                TAG,
                "VirtualDisplay alternado para espelhamento da tela principal " +
                    "(displayId=$virtualDisplayId); frames serão ajustados para 1024x768."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao alternar para espelhamento da tela principal", e)
        }
    }

    /**
     * Recria o VirtualDisplay com PUBLIC | OWN_CONTENT_ONLY, necessário para
     * lançar o Roblox diretamente nele via Shizuku (ActivityOptions
     * setLaunchDisplayId). Sai do fallback de espelhamento quando ativo.
     */
    private fun switchToOwnDisplay() {
        val projection = mediaProjection ?: return
        val reader = imageReader ?: return
        val handler = captureHandler ?: return
        try {
            ShizukuInputInjector.releaseAllBlocking()
            RemoteTouchService.instance?.releaseAllTouches()
            virtualDisplay?.release()
            virtualDisplay = null

            val display = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                VIRTUAL_DISPLAY_WIDTH,
                VIRTUAL_DISPLAY_HEIGHT,
                VIRTUAL_DISPLAY_DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                reader.surface,
                null,
                handler
            )
            if (display == null) {
                Log.e(
                    TAG,
                    "Retorno ao modo OWN_CONTENT_ONLY retornou VirtualDisplay null; " +
                        "restaurando espelhamento"
                )
                switchToMirrorDisplay()
                return
            }
            virtualDisplay = display
            virtualDisplayId = display.display?.displayId ?: 0
            isMirroringMainDisplay = false
            broadcastState()
            Log.i(
                TAG,
                "VirtualDisplay alternado para OWN_CONTENT_ONLY (displayId=$virtualDisplayId)."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao alternar para OWN_CONTENT_ONLY", e)
        }
    }

    /**
     * No modo de espelhamento da tela principal, o conteúdo é centralizado com
     * letterbox dentro do frame 1024x768. Calcula o retângulo real da tela do
     * celular e o estica para preencher todo o frame, eliminando as bordas pretas.
     */
    private fun fitMirrorFrameToTablet(source: Bitmap): Bitmap {
        val displayManager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val defaultDisplay = displayManager.getDisplay(Display.DEFAULT_DISPLAY)
        val displaySize = Point()
        if (defaultDisplay != null) {
            @Suppress("DEPRECATION")
            defaultDisplay.getRealSize(displaySize)
        }
        val displayW = if (displaySize.x > 0) displaySize.x.toFloat() else source.width.toFloat()
        val displayH = if (displaySize.y > 0) displaySize.y.toFloat() else source.height.toFloat()

        val srcW = source.width.toFloat()
        val srcH = source.height.toFloat()
        val scale = minOf(srcW / displayW, srcH / displayH)
        val contentW = displayW * scale
        val contentH = displayH * scale
        val left = (srcW - contentW) / 2f
        val top = (srcH - contentH) / 2f

        // Se o conteúdo já ocupa o frame inteiro, não há bordas para remover.
        if (contentW >= srcW - 1f && contentH >= srcH - 1f) return source

        val result = Bitmap.createBitmap(
            VIRTUAL_DISPLAY_WIDTH,
            VIRTUAL_DISPLAY_HEIGHT,
            Bitmap.Config.ARGB_8888
        )
        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val srcRect = Rect(
            left.toInt(),
            top.toInt(),
            (left + contentW).toInt(),
            (top + contentH).toInt()
        )
        val dstRect = Rect(0, 0, result.width, result.height)
        canvas.drawBitmap(source, srcRect, dstRect, paint)
        return result
    }

    /**
     * Loop de drenagem do MediaCodec encoder.
     * Recebe buffers codificados H.264 e entrega ao frameListener para transmissão.
     */
    private fun drainEncoderLoop() {
        mediaCodecHandler?.post {
            while (isRunning && mediaCodec != null) {
                try {
                    val bufferInfo = codecOutputBufferInfo ?: continue
                    val outputBufferIndex = mediaCodec!!.dequeueOutputBuffer(bufferInfo, 10_000)
                    when (outputBufferIndex) {
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // Formato de saída alterado (ex.: SPS/PPS).
                            val newFormat = mediaCodec!!.outputFormat
                            Log.i(TAG, "MediaCodec output format changed: $newFormat")
                        }
                        MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                            // Buffers de saída alterados (não esperado com Surface input).
                        }
                        MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            // Nenhum buffer disponível ainda, tenta novamente.
                        }
                        else -> {
                            if (outputBufferIndex >= 0) {
                                val encodedData = mediaCodec!!.getOutputBuffer(outputBufferIndex)
                                if (encodedData != null && bufferInfo.size > 0) {
                                    val nalData = ByteBuffer.allocate(bufferInfo.size)
                                    encodedData.position(bufferInfo.offset)
                                    encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                    nalData.put(encodedData)
                                    nalData.flip()
                                    val nalBytes = nalData.array()

                                    // Envia pacote H.264 para transmissão de rede.
                                    // Formato: [4 bytes: tamanho NAL big-endian] + [dados NAL]
                                    val nalWithSize = ByteBuffer.allocate(4 + nalBytes.size)
                                    nalWithSize.putInt(nalBytes.size)
                                    nalWithSize.put(nalBytes)
                                    frameListener?.invoke(nalWithSize.array())
                                }
                                mediaCodec!!.releaseOutputBuffer(outputBufferIndex, false)
                            }
                        }
                    }
                } catch (e: Exception) {
                    if (isRunning) Log.w(TAG, "Erro no drainEncoderLoop: ${e.message}", e)
                }
                // Reagenda próximo ciclo de drenagem.
                if (isRunning && mediaCodec != null) {
                    mediaCodecHandler?.postDelayed({ drainEncoderLoop() }, 1)
                }
            }
        }
    }

    /**
     * Inicializa o MediaCodec com os parâmetros fornecidos.
     * Retorna o codec e a superfície de entrada.
     * Lança exceção se não conseguir criar ou configurar o encoder.
     */
    private fun initMediaCodec(width: Int, height: Int, fps: Int, bitrateBps: Int): Pair<MediaCodec, Surface> {
        val codec = MediaCodec.createEncoderByType(MIME_TYPE_VIDEO)
        val format = MediaFormat.createVideoFormat(MIME_TYPE_VIDEO, width, height)
        // Par?metros universais (compatibilidade m?xima MediaTek/Snapdragon/Android 17):
        // sem BITRATE_MODE_CBR, sem max-bframes, sem KEY_LATENCY/priority (podem abortar o codec).
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps) // 2_500_000 bps
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps) // 45 com fallback para 30
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1) // 1 keyframe a cada segundo (reduz travamentos)
        format.setInteger(MediaFormat.KEY_PROFILE, MEDIACODEC_PROFILE) // H.264 Baseline
        format.setInteger(MediaFormat.KEY_LEVEL, MEDIACODEC_LEVEL)     // Level 3.1

        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val inputSurface = codec.createInputSurface()
        codec.start()

        return Pair(codec, inputSurface)
    }

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride

        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        buffer.rewind()
        padded.copyPixelsFromBuffer(buffer)

        if (paddedWidth == image.width) return padded

        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }

        // Ativa Wi-Fi de baixa latência (WifiLock) para evitar economia de energia na antena Wi-Fi.
        try {
            val wifiManager = getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wifiManager.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                "LunaMirrorVoiceLock"
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Não foi possível ativar WifiLock: ${e.message}")
        }
    }

    private fun cleanup() {
        val wasRunning = isRunning
        isRunning = false
        isMirroringMainDisplay = false

        // Restauração obrigatória: volta o celular ao tamanho/densidade normais
        // (wm size reset + wm density reset) via Shizuku, antes de qualquer outro
        // passo, para garantir que o display padrão não fique forçado.
        if (ShizukuBridge.isReady) {
            ShizukuBridge.resetDisplayOverride()
        } else {
            Log.w(TAG, "Reset de display não executado: Shizuku não está pronto (${ShizukuBridge.state})")
        }

        tcpServer?.stop()
        tcpServer = null

        // Solta os dedos remotos (Shizuku e fallback) antes de destruir o display.
        ShizukuInputInjector.releaseAllBlocking()
        RemoteTouchService.instance?.releaseAllTouches()

        virtualDisplay?.release()
        virtualDisplay = null
        virtualDisplayId = 0

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        // Limpa recursos do MediaCodec encoder.
        mediaCodecHandler?.removeCallbacksAndMessages(null)
        mediaCodec?.let {
            try {
                it.stop()
            } catch (_: Exception) {}
            try {
                it.release()
            } catch (_: Exception) {}
        }
        mediaCodec = null
        mediaCodecHandler = null
        mediaCodecThread?.quitSafely()
        mediaCodecThread = null
        codecOutputBufferInfo = null

        mediaProjection?.let { projection ->
            projection.unregisterCallback(projectionCallback)
            projection.stop()
        }
        mediaProjection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        wakeLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wakeLock = null

        wifiLock?.let { lock ->
            if (lock.isHeld) lock.release()
        }
        wifiLock = null

        latestFrame.set(null)
        jpegQuality = JPEG_QUALITY_DEFAULT
        videoBitrateBps = BITRATE_DEFAULT_BPS

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        if (wasRunning) {
            broadcastState()
        }
        Log.i(TAG, "Recursos do modo tablet liberados")
    }

    /** Limpa apenas recursos de captura (ImageReader, MediaCodec) sem parar o serviço,
     *  usado quando startProjection falha mas o serviço deve continuar vivo para
     *  reportar o erro via broadcast. */
    private fun cleanupPartial() {
        isRunning = false
        isMirroringMainDisplay = false

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

        virtualDisplay?.release()
        virtualDisplay = null
        virtualDisplayId = 0

        mediaCodecHandler?.removeCallbacksAndMessages(null)
        mediaCodec?.let {
            try {
                it.stop()
            } catch (_: Exception) {}
            try {
                it.release()
            } catch (_: Exception) {}
        }
        mediaCodec = null
        mediaCodecHandler = null
        mediaCodecThread?.quitSafely()
        mediaCodecThread = null
        codecOutputBufferInfo = null

        mediaProjection?.let { projection ->
            projection.unregisterCallback(projectionCallback)
            projection.stop()
        }
        mediaProjection = null

        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null

        latestFrame.set(null)
        Log.i(TAG, "Recursos de captura liberados (limpeza parcial)")
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tablet_mode)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(0, getString(R.string.notification_stop), stopPendingIntent)
            .build()
    }

    private fun startForegroundWithNotification() {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun broadcastState() {
        val intent = Intent(ACTION_STATE_CHANGED).apply {
            setPackage(packageName)
            putExtra(EXTRA_RUNNING, isRunning)
        }
        sendBroadcast(intent)
    }
}