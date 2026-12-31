package com.tabletmirror.host

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import java.util.Locale

/**
 * AccessibilityService que injeta os toques remotos recebidos do iPad.
 *
 * Comandos aceitos (uma linha por comando, coordenadas 1024x768):
 *   DOWN,slot,x,y | MOVE,slot,x,y | UP,slot,x,y   (slot de 0 a 4)
 * Também aceita o formato antigo sem slot: DOWN,x,y (equivale ao slot 0).
 *
 * Multi-toque com dispatchGesture:
 *  - Cada slot ativo tem seu próprio StrokeDescription com willContinue = true.
 *  - Toda continuação (MOVE/UP de qualquer slot) é enviada em um único
 *    GestureDescription contendo continueStroke() de TODOS os slots ativos;
 *    slots parados usam um path de comprimento zero. O MotionEventInjector do
 *    Android exige que o gesto de continuação contenha exatamente os strokes
 *    continuados do gesto anterior, sem strokes novos.
 *  - Por isso, enquanto o conjunto de dedos não muda, nenhum gesto é cancelado
 *    ou interrompido: soltar o dedo 1 (UP do slot 1) envia continueStroke com
 *    willContinue = false apenas para o slot 1; o dedo 0 (analógico) segue
 *    pressionado com willContinue = true.
 *  - O Android não permite acrescentar um novo ponteiro a uma cadeia de
 *    continuação em andamento. Quando um novo dedo desce com outros dedos já
 *    ativos, o serviço encerra a cadeia atual (UP de 1 ms em todos) e inicia
 *    imediatamente um novo gesto com todos os dedos ativos + o novo dedo, nas
 *    mesmas coordenadas em que estavam. O jogo vê um cancelamento/UP seguido
 *    de DOWN no mesmo ponto; a partir daí os dois dedos evoluem juntos sem
 *    interrupção até que o conjunto de dedos mude novamente.
 *  - A duração de cada continuação é medida em relação ao último gesto
 *    despachado (não ao último movimento do slot), evitando acúmulo de atraso
 *    quando dois ou mais dedos se movem alternadamente.
 */
class RemoteTouchService : AccessibilityService() {

    companion object {
        private const val TAG = "RemoteTouchService"

        private const val STROKE_MIN_DURATION_MS = 1L
        private const val STROKE_MAX_DURATION_MS = 50L

        /** Slots de dedo suportados (0 a 4), igual ao limite do cliente iOS. */
        const val MAX_SLOTS = 5

        @Volatile
        var instance: RemoteTouchService? = null
            internal set

        /** Verifica se o RemoteTouchService está habilitado nas configurações de Acessibilidade. */
        fun isEnabled(context: Context): Boolean {
            val accessibilityOn = Settings.Secure.getInt(
                context.contentResolver,
                Settings.Secure.ACCESSIBILITY_ENABLED,
                0
            ) == 1
            if (!accessibilityOn) return false

            val expected = ComponentName(context, RemoteTouchService::class.java)
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false

            val splitter = TextUtils.SimpleStringSplitter(':')
            splitter.setString(enabledServices)
            while (splitter.hasNext()) {
                val component = ComponentName.unflattenFromString(splitter.next())
                if (expected == component) return true
            }
            return false
        }
    }

    private class PointerSlot {
        var active: Boolean = false
        var lastX: Float = 0f
        var lastY: Float = 0f
        var stroke: GestureDescription.StrokeDescription? = null
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val slots = Array(MAX_SLOTS) { PointerSlot() }

    /** uptimeMillis do último gesto despachado; mantém a linha do tempo alinhada ao relógio real. */
    private var lastDispatchTimeMs = 0L

    /** Sequência do último gesto despachado; callbacks de gestos antigos são ignorados. */
    private var gestureSequence = 0L
    private var latestGestureSequence = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        resetAllSlots()
        instance = this
        Log.i(TAG, "RemoteTouchService conectado")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Não precisamos observar eventos; apenas injetar gestos.
    }

    override fun onInterrupt() {
        if (!releaseAllPointers(keepSlotsActive = false)) {
            resetAllSlots()
        }
    }

    override fun onDestroy() {
        resetAllSlots()
        instance = null
        super.onDestroy()
    }

    /** Recebe "DOWN,slot,x,y" | "MOVE,slot,x,y" | "UP,slot,x,y" (pode ser chamado de qualquer thread). */
    fun handleCommand(line: String) {
        val parts = line.trim().split(',')
        if (parts.size != 4 && parts.size != 3) {
            Log.w(TAG, "Comando de toque inválido: $line")
            return
        }

        val action = parts[0].trim().uppercase(Locale.US)
        val slotIndex: Int
        val rawX: String
        val rawY: String

        if (parts.size == 4) {
            slotIndex = parts[1].trim().toIntOrNull() ?: -1
            rawX = parts[2].trim()
            rawY = parts[3].trim()
        } else {
            // Compatibilidade com o formato antigo "DOWN,x,y".
            slotIndex = 0
            rawX = parts[1].trim()
            rawY = parts[2].trim()
        }

        val x = rawX.toFloatOrNull()
        val y = rawY.toFloatOrNull()
        if (slotIndex < 0 || slotIndex >= MAX_SLOTS || x == null || y == null) {
            Log.w(TAG, "Comando de toque inválido: $line")
            return
        }

        mainHandler.post { dispatchTouch(action, slotIndex, x, y) }
    }

    /** Solta todos os dedos ativos (ex.: quando o iPad desconecta no meio de um toque). */
    fun releaseAllTouches() {
        // Se já estamos na main thread (ex.: cleanup do TabletModeService), executa
        // na hora, enquanto o VirtualDisplay ainda existe para receber o UP.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!releaseAllPointers(keepSlotsActive = false)) {
                resetAllSlots()
            }
            return
        }
        mainHandler.post {
            if (!releaseAllPointers(keepSlotsActive = false)) {
                resetAllSlots()
            }
        }
    }

    private fun dispatchTouch(action: String, slotIndex: Int, rawX: Float, rawY: Float) {
        val maxX = (TabletModeService.VIRTUAL_DISPLAY_WIDTH - 1).toFloat()
        val maxY = (TabletModeService.VIRTUAL_DISPLAY_HEIGHT - 1).toFloat()
        val x = rawX.coerceIn(0f, maxX)
        val y = rawY.coerceIn(0f, maxY)

        when (action) {
            "DOWN" -> downSlot(slotIndex, x, y)
            "MOVE" -> moveSlot(slotIndex, x, y)
            "UP" -> upSlot(slotIndex, x, y)
            else -> Log.w(TAG, "Ação de toque desconhecida: $action")
        }
    }

    private fun downSlot(slotIndex: Int, x: Float, y: Float) {
        val hasActivePointers = slots.any { it.active && it.stroke != null }

        if (hasActivePointers) {
            // Não é possível acrescentar um novo ponteiro a uma cadeia de continuação:
            // solta todos com UP curto e recria o gesto com todos os dedos + este,
            // nas mesmas coordenadas em que estavam.
            if (!releaseAllPointers(keepSlotsActive = true)) {
                resetAllSlots()
                return
            }
        }

        val now = SystemClock.uptimeMillis()
        val target = slots[slotIndex]
        target.active = true
        target.lastX = x
        target.lastY = y

        val freshStrokes = ArrayList<GestureDescription.StrokeDescription>(MAX_SLOTS)
        val updated = ArrayList<Pair<Int, GestureDescription.StrokeDescription>>(MAX_SLOTS)

        for (i in slots.indices) {
            val slot = slots[i]
            if (!slot.active) continue
            val path = Path().apply { moveTo(slot.lastX, slot.lastY) }
            val stroke = GestureDescription.StrokeDescription(
                path,
                0L,
                STROKE_MIN_DURATION_MS,
                true
            )
            freshStrokes.add(stroke)
            updated.add(i to stroke)
        }

        if (!dispatchStrokes(freshStrokes)) {
            resetAllSlots()
            return
        }
        lastDispatchTimeMs = now
        for ((index, stroke) in updated) {
            slots[index].stroke = stroke
        }
    }

    private fun moveSlot(slotIndex: Int, x: Float, y: Float) {
        val target = slots[slotIndex]
        if (!target.active || target.stroke == null) return
        if (x == target.lastX && y == target.lastY) return

        val now = SystemClock.uptimeMillis()
        val duration = nextDuration(now)

        val strokes = ArrayList<GestureDescription.StrokeDescription>(MAX_SLOTS)
        val updated = ArrayList<Pair<Int, GestureDescription.StrokeDescription>>(MAX_SLOTS)

        for (i in slots.indices) {
            val slot = slots[i]
            val previous = slot.stroke
            if (!slot.active || previous == null) continue

            val isTarget = (i == slotIndex)
            val path = Path().apply {
                moveTo(slot.lastX, slot.lastY)
                if (isTarget) lineTo(x, y)
            }
            val next = previous.continueStroke(path, 0L, duration, true)
            strokes.add(next)
            updated.add(i to next)
        }

        if (!dispatchStrokes(strokes)) {
            resetAllSlots()
            return
        }
        lastDispatchTimeMs = now
        for ((index, stroke) in updated) {
            slots[index].stroke = stroke
        }
        target.lastX = x
        target.lastY = y
    }

    private fun upSlot(slotIndex: Int, x: Float, y: Float) {
        val target = slots[slotIndex]
        if (!target.active || target.stroke == null) return

        val now = SystemClock.uptimeMillis()
        val duration = nextDuration(now)

        val strokes = ArrayList<GestureDescription.StrokeDescription>(MAX_SLOTS)
        val updated = ArrayList<Pair<Int, GestureDescription.StrokeDescription>>(MAX_SLOTS)

        for (i in slots.indices) {
            val slot = slots[i]
            val previous = slot.stroke
            if (!slot.active || previous == null) continue

            val isTarget = (i == slotIndex)
            val path = Path().apply {
                moveTo(slot.lastX, slot.lastY)
                if (isTarget && (x != slot.lastX || y != slot.lastY)) {
                    lineTo(x, y)
                }
            }
            // O slot que sobe termina o stroke (willContinue = false);
            // os demais continuam com o ponteiro pressionado.
            val next = previous.continueStroke(path, 0L, duration, !isTarget)
            strokes.add(next)
            updated.add(i to next)
        }

        if (!dispatchStrokes(strokes)) {
            resetAllSlots()
            return
        }
        lastDispatchTimeMs = now
        for ((index, stroke) in updated) {
            if (index == slotIndex) {
                slots[index].active = false
                slots[index].stroke = null
            } else {
                slots[index].stroke = stroke
            }
        }
        target.lastX = x
        target.lastY = y
    }

    /**
     * Envia continuações com willContinue = false para todos os slots ativos.
     * Se keepSlotsActive for true, os slots continuam marcados como ativos
     * (para serem recriados em um novo gesto logo em seguida).
     */
    private fun releaseAllPointers(keepSlotsActive: Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        val duration = nextDuration(now)
        val strokes = ArrayList<GestureDescription.StrokeDescription>(MAX_SLOTS)
        val indices = ArrayList<Int>(MAX_SLOTS)

        for (i in slots.indices) {
            val slot = slots[i]
            val previous = slot.stroke
            if (!slot.active || previous == null) continue

            val path = Path().apply { moveTo(slot.lastX, slot.lastY) }
            val stroke = previous.continueStroke(path, 0L, duration, false)
            strokes.add(stroke)
            indices.add(i)
        }

        if (strokes.isEmpty()) return true
        if (!dispatchStrokes(strokes)) return false

        lastDispatchTimeMs = now
        for (index in indices) {
            slots[index].stroke = null
            if (!keepSlotsActive) {
                slots[index].active = false
            }
        }
        return true
    }

    /**
     * Duração da próxima continuação: tempo real desde o último gesto despachado,
     * limitado entre 1 ms e 50 ms. Assim eventos em rajada são reproduzidos
     * rapidamente e eventos a 60 Hz ficam sincronizados com o relógio.
     */
    private fun nextDuration(now: Long): Long {
        if (lastDispatchTimeMs == 0L) return STROKE_MIN_DURATION_MS
        return (now - lastDispatchTimeMs).coerceIn(
            STROKE_MIN_DURATION_MS,
            STROKE_MAX_DURATION_MS
        )
    }

    private fun dispatchStrokes(strokes: List<GestureDescription.StrokeDescription>): Boolean {
        if (strokes.isEmpty()) return false

        val builder = GestureDescription.Builder()
        for (stroke in strokes) {
            builder.addStroke(stroke)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val displayId = TabletModeService.virtualDisplayId
            builder.setDisplayId(if (displayId > 0) displayId else Display.DEFAULT_DISPLAY)
        }

        gestureSequence++
        val sequence = gestureSequence
        latestGestureSequence = sequence
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCancelled(gestureDescription: GestureDescription?) {
                // Um gesto cancelado (ex.: toque real na tela do celular) quebra a
                // cadeia de continuações; volta ao estado limpo para o próximo DOWN.
                if (sequence == latestGestureSequence) {
                    Log.w(TAG, "Gesto cancelado pelo sistema; slots reiniciados")
                    resetAllSlots()
                }
            }
        }

        val dispatched = dispatchGesture(builder.build(), callback, null)
        if (!dispatched) {
            Log.w(TAG, "dispatchGesture retornou false")
        }
        return dispatched
    }

    private fun resetAllSlots() {
        for (slot in slots) {
            slot.active = false
            slot.stroke = null
        }
        lastDispatchTimeMs = 0L
    }
}
