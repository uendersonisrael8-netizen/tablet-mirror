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
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * ForegroundService do modo tablet.
 *
 * Responsabilidades:
 *  - Criar e gerenciar o VirtualDisplay 1024x768 @ 160 dpi (proporção 4:3);
 *  - Capturar frames em tempo real com ImageReader e converter cada frame em JPEG (65%);
 *  - Manter CPU e VirtualDisplay ativos com PARTIAL_WAKE_LOCK mesmo com a tela apagada;
 *  - Liberar todos os recursos ao parar, restaurando o comportamento normal do celular.
 */
class TabletModeService : Service() {

    companion object {
        private const val TAG = "TabletModeService"

        const val ACTION_START = "com.tabletmirror.host.action.START"
        const val ACTION_STOP = "com.tabletmirror.host.action.STOP"
        const val ACTION_STATE_CHANGED = "com.tabletmirror.host.action.STATE_CHANGED"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_RUNNING = "extra_running"

        const val VIRTUAL_DISPLAY_NAME = "TabletModeVirtualDisplay"
        const val VIRTUAL_DISPLAY_WIDTH = 1024
        const val VIRTUAL_DISPLAY_HEIGHT = 768
        const val VIRTUAL_DISPLAY_DPI = 160
        const val JPEG_QUALITY = 65

        private const val NOTIFICATION_CHANNEL_ID = "tablet_mode_service"
        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TAG = "TabletMirror:TabletModeWakeLock"

        /** Indica se o VirtualDisplay está ativo. */
        @Volatile
        var isRunning: Boolean = false
            internal set

        /** ID do display lógico do VirtualDisplay ativo (0 quando inativo). */
        @Volatile
        var virtualDisplayId: Int = 0
            internal set

        /**
         * Callback opcional chamado a cada frame capturado, já convertido em JPEG.
         * Será usado pela transmissão de rede nas próximas etapas.
         */
        @Volatile
        var frameListener: ((ByteArray) -> Unit)? = null

        private val latestJpeg = AtomicReference<ByteArray?>(null)

        /** Último frame capturado em JPEG, ou null se nenhum frame foi capturado ainda. */
        fun latestFrame(): ByteArray? = latestJpeg.get()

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
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tcpServer: MirrorTcpServer? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection encerrado pelo sistema")
            stopSelf()
        }
    }

    private val imageListener = ImageReader.OnImageAvailableListener { reader ->
        val image = reader.acquireLatestImage() ?: return@OnImageAvailableListener
        var bitmap: Bitmap? = null
        try {
            bitmap = imageToBitmap(image)
            val out = ByteArrayOutputStream(64 * 1024)
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                val jpeg = out.toByteArray()
                latestJpeg.set(jpeg)
                frameListener?.invoke(jpeg)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Falha ao converter frame para JPEG", e)
        } finally {
            bitmap?.recycle()
            image.close()
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData: Intent? =
                    IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)

                if (resultCode != Activity.RESULT_OK || resultData == null) {
                    Log.w(TAG, "Início solicitado sem consentimento válido do MediaProjection")
                    stopSelf()
                    return START_NOT_STICKY
                }

                // Android 14+: só entra em foreground com tipo mediaProjection depois de
                // receber resultCode/data válidos, e ANTES de getMediaProjection().
                startForegroundWithNotification()

                if (!isRunning) {
                    startProjection(resultCode, resultData)
                }
                return START_NOT_STICKY
            }
            else -> {
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Ao sair do app (tarefa removida), restaura o comportamento normal do celular.
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        cleanup()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startProjection(resultCode: Int, resultData: Intent) {
        try {
            val projectionManager =
                getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val projection = projectionManager.getMediaProjection(resultCode, resultData)
            if (projection == null) {
                Log.e(TAG, "MediaProjection retornou null")
                stopSelf()
                return
            }
            mediaProjection = projection

            // Android 14+: o callback precisa ser registrado antes de createVirtualDisplay().
            projection.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

            val thread = HandlerThread("TabletModeCapture").apply { start() }
            captureThread = thread
            val handler = Handler(thread.looper)
            captureHandler = handler

            val width = VIRTUAL_DISPLAY_WIDTH
            val height = VIRTUAL_DISPLAY_HEIGHT

            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            imageReader = reader
            reader.setOnImageAvailableListener(imageListener, handler)

            // AUTO_MIRROR espelha a tela padrão do celular (onde o jogo roda de fato).
            // PUBLIC é necessário para que o AccessibilityService receba um
            // MotionEventInjector para este display e consiga injetar os gestos
            // (displays privados têm os gestos cancelados pelo Android).
            val displayFlags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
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
            virtualDisplay = display
            virtualDisplayId = display?.display?.displayId ?: 0

            // O servidor TCP (vídeo JPEG + comandos de toque) sobe junto com o VirtualDisplay.
            // O bind roda em thread própria dentro de MirrorTcpServer.start(), nunca na main thread.
            tcpServer = MirrorTcpServer(onStateChanged = { broadcastState() }).also { it.start() }

            isRunning = true
            broadcastState()
            val virtualSwDp = minOf(width, height) * 160 / VIRTUAL_DISPLAY_DPI
            val defaultSwDp = resources.configuration.smallestScreenWidthDp
            Log.i(
                TAG,
                "VirtualDisplay ${width}x${height} @ ${VIRTUAL_DISPLAY_DPI}dpi criado " +
                    "(displayId=$virtualDisplayId, sw=${virtualSwDp}dp, tablet=${virtualSwDp >= 600}). " +
                    "O jogo roda na tela padrão (sw=${defaultSwDp}dp, tablet=${defaultSwDp >= 600}); " +
                    "o VirtualDisplay apenas espelha essa tela."
            )
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao iniciar o VirtualDisplay", e)
            cleanup()
            stopSelf()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun cleanup() {
        val wasRunning = isRunning
        isRunning = false

        tcpServer?.stop()
        tcpServer = null

        virtualDisplay?.release()
        virtualDisplay = null
        virtualDisplayId = 0

        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.close()
        imageReader = null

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

        latestJpeg.set(null)

        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)

        if (wasRunning) {
            broadcastState()
        }
        Log.i(TAG, "Recursos do modo tablet liberados")
    }

    /** Converte a imagem RGBA_8888 do ImageReader em Bitmap, removendo o row padding. */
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
