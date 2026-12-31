package com.tabletmirror.host

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Injeção direta de toques no display virtual via Shizuku + InputManager.
 *
 * O cliente iPad envia linhas "DOWN,slot,x,y" / "MOVE,slot,x,y" / "UP,slot,x,y"
 * em coordenadas 1024x768 (slot 0..4). Cada linha vira um MotionEvent
 * multitouch com source SOURCE_TOUCHSCREEN e displayId do VirtualDisplay, que é
 * injetado pelo binder IInputManager.injectInputEvent (modo assíncrono) usando
 * o privilégio do Shizuku. Todos os eventos passam por uma HandlerThread única
 * para preservar a ordem DOWN -> MOVE -> UP.
 *
 * Em Android 10+ o displayId é aplicado no próprio MotionEvent (método oculto
 * MotionEvent.obtain com displayId / setDisplayId, liberados pelo
 * HiddenApiBypass). Em Android 8/9 o MotionEvent não possui displayId; nesses
 * casos o injetor só atua no display padrão e devolve false para que o
 * RemoteTouchService (AccessibilityService) faça o fallback.
 */
@SuppressLint("BlockedPrivateApi")
object ShizukuInputInjector {

    private const val TAG = "ShizukuInput"
    private const val MAX_SLOTS = 5
    private const val INJECT_MODE_ASYNC = 0

    private class Pointer(val id: Int, var x: Float, var y: Float)

    private data class TouchCommand(
        val action: String,
        val slot: Int,
        val x: Float,
        val y: Float
    )

    private val workerLock = Any()
    private val stateLock = Any()

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile
    private var appContext: Context? = null

    // Estado dos ponteiros ativos (slot -> Pointer), manipulado só na worker thread.
    private val activePointers = LinkedHashMap<Int, Pointer>()
    private var downTime = 0L

    // Cache do proxy IInputManager e do método injectInputEvent.
    private var inputManagerProxy: Any? = null
    private var injectMethod: Method? = null

    // Cache do método oculto MotionEvent.obtain(..., source, displayId, flags).
    private var obtain15Resolved = false
    private var obtain15Method: Method? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /**
     * Tenta tratar uma linha de toque via Shizuku.
     *
     * Retorna true se o comando foi aceito e será injetado (ou ignorado por ser
     * inválido/duplicado no estado atual); retorna false quando o Shizuku não
     * está pronto ou o display de destino não é suportado, para que o chamador
     * use o RemoteTouchService como fallback.
     */
    fun tryHandleCommand(line: String): Boolean {
        if (!ShizukuBridge.isReady) return false

        val command = parseCommand(line) ?: return false
        val displayId = targetDisplayId()
        if (displayId != Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Android 8/9 não tem displayId em MotionEvent: não dá para mirar o VirtualDisplay.
            return false
        }

        val handler = ensureWorker() ?: return false
        return handler.post { injectTouch(command, line, displayId) }
    }

    /** Solta todos os dedos ativos de forma assíncrona (ex.: cliente desconectou). */
    fun releaseAll() {
        val handler = synchronized(workerLock) { workerHandler } ?: return
        handler.post { releaseAllOnWorker() }
    }

    /**
     * Solta todos os dedos e aguarda a injeção terminar (com timeout curto).
     * Usado antes de destruir/trocar o VirtualDisplay.
     */
    fun releaseAllBlocking(timeoutMs: Long = 300L) {
        val handler = synchronized(workerLock) { workerHandler } ?: return
        if (Looper.myLooper() == handler.looper) {
            releaseAllOnWorker()
            return
        }
        val latch = CountDownLatch(1)
        val posted = handler.post {
            try {
                releaseAllOnWorker()
            } finally {
                latch.countDown()
            }
        }
        if (posted) {
            try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** Limpa o estado dos dedos sem injetar nada (ex.: binder do Shizuku morreu). */
    fun resetState() {
        synchronized(stateLock) {
            activePointers.clear()
            downTime = 0L
        }
        invalidateService()
    }

    /** Descarta o proxy do IInputManager em cache (ex.: binder morto/reconectado). */
    fun invalidateService() {
        synchronized(workerLock) {
            inputManagerProxy = null
            injectMethod = null
        }
    }

    private fun ensureWorker(): Handler? {
        synchronized(workerLock) {
            workerHandler?.let { return it }
            val thread = HandlerThread("ShizukuInputInjector").apply { start() }
            workerThread = thread
            val handler = Handler(thread.looper)
            workerHandler = handler
            return handler
        }
    }

    private fun parseCommand(line: String): TouchCommand? {
        val parts = line.trim().split(',')
        if (parts.size != 4 && parts.size != 3) return null

        val action = parts[0].trim().uppercase(Locale.US)
        if (action != "DOWN" && action != "MOVE" && action != "UP") return null

        val slot: Int
        val rawX: String
        val rawY: String
        if (parts.size == 4) {
            slot = parts[1].trim().toIntOrNull() ?: return null
            rawX = parts[2].trim()
            rawY = parts[3].trim()
        } else {
            slot = 0
            rawX = parts[1].trim()
            rawY = parts[2].trim()
        }

        val x = rawX.toFloatOrNull() ?: return null
        val y = rawY.toFloatOrNull() ?: return null
        if (slot < 0 || slot >= MAX_SLOTS) return null

        return TouchCommand(action, slot, x, y)
    }

    /** Display de destino: virtual no modo tablet real, padrão no fallback espelhado. */
    private fun targetDisplayId(): Int {
        if (TabletModeService.isMirroringMainDisplay) return Display.DEFAULT_DISPLAY
        val virtualId = TabletModeService.virtualDisplayId
        return if (virtualId > 0) virtualId else Display.DEFAULT_DISPLAY
    }

    /**
     * Converte coordenadas 1024x768 do iPad para as coordenadas reais do display.
     * No VirtualDisplay 1024x768 @ 160 dpi o mapeamento é 1:1; no fallback de
     * espelhamento a coordenada normalizada é escalada para o tamanho real da
     * tela padrão (que foi esticada para preencher o frame 1024x768).
     */
    private fun mapCoordinates(rawX: Float, rawY: Float, displayId: Int): Pair<Float, Float> {
        val virtualWidth = TabletModeService.VIRTUAL_DISPLAY_WIDTH
        val virtualHeight = TabletModeService.VIRTUAL_DISPLAY_HEIGHT
        var width = virtualWidth
        var height = virtualHeight

        val context = appContext
        if (context != null) {
            try {
                val displayManager =
                    context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val display = displayManager.getDisplay(displayId)
                if (display != null) {
                    val size = Point()
                    @Suppress("DEPRECATION")
                    display.getRealSize(size)
                    if (size.x > 0 && size.y > 0) {
                        width = size.x
                        height = size.y
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Falha ao obter tamanho do display $displayId", e)
            }
        }

        if (displayId != Display.DEFAULT_DISPLAY &&
            width == virtualWidth &&
            height == virtualHeight
        ) {
            return rawX.coerceIn(0f, (width - 1).toFloat()) to
                rawY.coerceIn(0f, (height - 1).toFloat())
        }

        val normX = (rawX / virtualWidth.toFloat()).coerceIn(0f, 1f)
        val normY = (rawY / virtualHeight.toFloat()).coerceIn(0f, 1f)
        return (normX * (width - 1)) to (normY * (height - 1))
    }

    private fun injectTouch(command: TouchCommand, originalLine: String, displayId: Int) {
        val (x, y) = mapCoordinates(command.x, command.y, displayId)
        val success = synchronized(stateLock) {
            when (command.action) {
                "DOWN" -> handleDown(command.slot, x, y, displayId)
                "MOVE" -> handleMove(command.slot, x, y, displayId)
                "UP" -> handleUp(command.slot, x, y, displayId)
                else -> true
            }
        }
        if (!success) {
            // Se a injeção direta falhou (binder/permissão/API), cai no fallback
            // de acessibilidade para não perder o toque.
            Log.w(TAG, "Injeção via Shizuku falhou para '$originalLine'; usando fallback")
            RemoteTouchService.instance?.handleCommand(originalLine)
        }
    }

    private fun handleDown(slot: Int, x: Float, y: Float, displayId: Int): Boolean {
        if (activePointers.containsKey(slot)) {
            // DOWN duplicado para um dedo já ativo: ignora.
            return true
        }

        val now = SystemClock.uptimeMillis()
        val wasEmpty = activePointers.isEmpty()
        val pointer = Pointer(slot, x, y)
        activePointers[slot] = pointer
        if (wasEmpty) downTime = now

        val action = if (wasEmpty) {
            MotionEvent.ACTION_DOWN
        } else {
            val index = activePointers.keys.indexOf(slot)
            MotionEvent.ACTION_POINTER_DOWN or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }

        val ok = injectCurrentPointers(action, displayId)
        if (!ok) {
            activePointers.remove(slot)
            if (wasEmpty) downTime = 0L
        }
        return ok
    }

    private fun handleMove(slot: Int, x: Float, y: Float, displayId: Int): Boolean {
        // Slot desconhecido (ex.: DOWN caiu no fallback): devolve false para o
        // RemoteTouchService continuar recebendo MOVE/UP desse dedo.
        val pointer = activePointers[slot] ?: return false
        if (pointer.x == x && pointer.y == y) return true
        pointer.x = x
        pointer.y = y
        return injectCurrentPointers(MotionEvent.ACTION_MOVE, displayId)
    }

    private fun handleUp(slot: Int, x: Float, y: Float, displayId: Int): Boolean {
        // Slot desconhecido: deixa o UP seguir para o fallback.
        val pointer = activePointers[slot] ?: return false
        pointer.x = x
        pointer.y = y

        val isLast = activePointers.size == 1
        val action = if (isLast) {
            MotionEvent.ACTION_UP
        } else {
            val index = activePointers.keys.indexOf(slot)
            MotionEvent.ACTION_POINTER_UP or (index shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        }

        val ok = injectCurrentPointers(action, displayId)
        activePointers.remove(slot)
        if (isLast) downTime = 0L
        return ok
    }

    private fun releaseAllOnWorker() {
        synchronized(stateLock) {
            if (activePointers.isEmpty()) {
                downTime = 0L
                return
            }
            val displayId = targetDisplayId()
            injectCurrentPointers(MotionEvent.ACTION_CANCEL, displayId)
            activePointers.clear()
            downTime = 0L
        }
    }

    private fun injectCurrentPointers(action: Int, displayId: Int): Boolean {
        val event = buildMotionEvent(action, displayId)
        if (event == null) {
            Log.w(TAG, "Não foi possível criar MotionEvent (action=$action, display=$displayId)")
            return false
        }
        return injectEvent(event, displayId)
    }

    private fun buildMotionEvent(action: Int, displayId: Int): MotionEvent? {
        val count = activePointers.size
        if (count == 0) return null

        val properties = Array(count) { MotionEvent.PointerProperties() }
        val coords = Array(count) { MotionEvent.PointerCoords() }
        var i = 0
        for (pointer in activePointers.values) {
            properties[i].id = pointer.id
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER
            coords[i].x = pointer.x
            coords[i].y = pointer.y
            coords[i].pressure = 1f
            coords[i].size = 1f
            i++
        }

        val eventTime = SystemClock.uptimeMillis()
        val source = InputDevice.SOURCE_TOUCHSCREEN
        return createMotionEvent(
            downTime = downTime,
            eventTime = eventTime,
            action = action,
            properties = properties,
            coords = coords,
            source = source,
            displayId = displayId
        )
    }

    private fun createMotionEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        properties: Array<MotionEvent.PointerProperties>,
        coords: Array<MotionEvent.PointerCoords>,
        source: Int,
        displayId: Int
    ): MotionEvent? {
        val count = properties.size

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hidden = resolveObtain15Method()
            if (hidden != null) {
                try {
                    val event = hidden.invoke(
                        null,
                        downTime, eventTime, action, count, properties, coords,
                        0, 0, 1f, 1f, 0, 0, source, displayId, 0
                    ) as? MotionEvent
                    if (event != null) return event
                } catch (e: Throwable) {
                    Log.w(TAG, "MotionEvent.obtain(displayId) falhou: ${e.message}")
                }
            }
        }

        // Fallback público (14 parâmetros: source + flags); displayId começa em 0.
        val event = try {
            MotionEvent.obtain(
                downTime, eventTime, action, count, properties, coords,
                0, 0, 1f, 1f, 0, 0, source, 0
            )
        } catch (e: Throwable) {
            Log.w(TAG, "MotionEvent.obtain falhou: ${e.message}")
            return null
        }

        if (displayId != Display.DEFAULT_DISPLAY) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                event.recycle()
                return null
            }
            try {
                val setDisplayId = MotionEvent::class.java.getDeclaredMethod(
                    "setDisplayId",
                    java.lang.Integer.TYPE
                )
                setDisplayId.isAccessible = true
                setDisplayId.invoke(event, displayId)
            } catch (e: Throwable) {
                Log.w(TAG, "Falha ao aplicar displayId=$displayId no MotionEvent", e)
                event.recycle()
                return null
            }
        }
        return event
    }

    private fun resolveObtain15Method(): Method? {
        if (obtain15Resolved) return obtain15Method
        obtain15Resolved = true
        return try {
            val method = MotionEvent::class.java.getDeclaredMethod(
                "obtain",
                java.lang.Long.TYPE, // downTime
                java.lang.Long.TYPE, // eventTime
                java.lang.Integer.TYPE, // action
                java.lang.Integer.TYPE, // pointerCount
                Array<MotionEvent.PointerProperties>::class.java,
                Array<MotionEvent.PointerCoords>::class.java,
                java.lang.Integer.TYPE, // metaState
                java.lang.Integer.TYPE, // buttonState
                java.lang.Float.TYPE, // xPrecision
                java.lang.Float.TYPE, // yPrecision
                java.lang.Integer.TYPE, // deviceId
                java.lang.Integer.TYPE, // edgeFlags
                java.lang.Integer.TYPE, // source
                java.lang.Integer.TYPE, // displayId
                java.lang.Integer.TYPE  // flags
            )
            method.isAccessible = true
            obtain15Method = method
            method
        } catch (e: Throwable) {
            Log.w(TAG, "MotionEvent.obtain com displayId não disponível nesta API: ${e.message}")
            obtain15Method = null
            null
        }
    }

    private fun ensureInputManager(): Boolean {
        if (inputManagerProxy != null && injectMethod != null) return true
        return try {
            val binder: IBinder = SystemServiceHelper.getSystemService("input")
            val wrapper = ShizukuBinderWrapper(binder)
            val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
            val proxy = stubClass.getMethod("asInterface", IBinder::class.java)
                .invoke(null, wrapper)

            val method = try {
                proxy.javaClass.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    java.lang.Integer.TYPE
                )
            } catch (_: NoSuchMethodException) {
                Class.forName("android.hardware.input.IInputManager").getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    java.lang.Integer.TYPE
                )
            }
            method.isAccessible = true
            inputManagerProxy = proxy
            injectMethod = method
            true
        } catch (e: Throwable) {
            val cause = if (e is InvocationTargetException) e.targetException ?: e else e
            Log.e(TAG, "Falha ao obter IInputManager via Shizuku: ${cause.message}", cause)
            inputManagerProxy = null
            injectMethod = null
            false
        }
    }

    private fun injectEvent(event: MotionEvent, displayId: Int): Boolean {
        if (!ensureInputManager()) {
            event.recycle()
            return false
        }
        val proxy = inputManagerProxy
        val method = injectMethod
        if (proxy == null || method == null) {
            event.recycle()
            return false
        }
        return try {
            val ok = method.invoke(proxy, event, INJECT_MODE_ASYNC) as? Boolean ?: false
            if (!ok) {
                Log.w(TAG, "injectInputEvent retornou false (display=$displayId)")
            }
            ok
        } catch (e: Throwable) {
            val cause = if (e is InvocationTargetException) e.targetException ?: e else e
            Log.w(TAG, "injectInputEvent falhou (display=$displayId): ${cause.message}", cause)
            invalidateService()
            false
        } finally {
            event.recycle()
        }
    }
}
