package com.tabletmirror.host

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.CopyOnWriteArrayList
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Ponte com o Shizuku.
 *
 * O Shizuku expõe os serviços do sistema (activity_task/activity e input) com
 * privilégio de shell (UID 2000) ou root (UID 0), permitindo:
 *  - lançar o Roblox diretamente em um VirtualDisplay (ActivityOptions
 *    setLaunchDisplayId) sem as restrições de apps comuns;
 *  - injetar MotionEvents multitouch diretamente no display virtual via
 *    IInputManager.injectInputEvent.
 *
 * Esta classe cuida do estado do binder, da permissão e do lançamento de
 * Activities. A injeção de toque fica em ShizukuInputInjector.
 */
@SuppressLint("BlockedPrivateApi")
object ShizukuBridge {

    private const val TAG = "ShizukuBridge"
    private const val REQUEST_CODE_PERMISSION = 4242
    private const val ROBLOX_PACKAGE = "com.roblox.client"
    private const val ROBLOX_SPLASH_ACTIVITY = "com.roblox.client.startup.ActivitySplash"
    private const val CALLING_PACKAGE = "com.android.shell"

    enum class State {
        /** Shizuku não está rodando (binder ausente/morto). */
        NOT_RUNNING,

        /** Shizuku rodando, mas o app ainda não tem permissão. */
        PERMISSION_REQUIRED,

        /** Shizuku rodando e com permissão concedida. */
        READY
    }

    @Volatile
    var state: State = State.NOT_RUNNING
        private set

    val isReady: Boolean
        get() = state == State.READY

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    private var initialized = false

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        ShizukuInputInjector.invalidateService()
        refreshState()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        ShizukuInputInjector.resetState()
        updateState(State.NOT_RUNNING)
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == REQUEST_CODE_PERMISSION) {
                refreshState()
            }
        }

    /** Registra os listeners do Shizuku. Deve ser chamado uma única vez no Application. */
    fun init(context: Context) {
        if (initialized) return
        initialized = true
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (e: Throwable) {
            Log.w(TAG, "Falha ao registrar listeners do Shizuku", e)
        }
        refreshState()
    }

    fun addListener(listener: () -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: () -> Unit) {
        listeners.remove(listener)
    }

    /** Consulta o estado atual do binder e da permissão. */
    fun refreshState() {
        val newState = try {
            when {
                !Shizuku.pingBinder() -> State.NOT_RUNNING
                Shizuku.isPreV11() -> State.READY
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED -> State.READY
                else -> State.PERMISSION_REQUIRED
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Falha ao consultar estado do Shizuku: ${e.message}")
            State.NOT_RUNNING
        }
        updateState(newState)
    }

    private fun updateState(newState: State) {
        if (state == newState) return
        state = newState
        Log.i(TAG, "Estado do Shizuku: $newState")
        mainHandler.post {
            for (listener in listeners) {
                try {
                    listener()
                } catch (e: Exception) {
                    Log.w(TAG, "Listener de estado do Shizuku falhou", e)
                }
            }
        }
    }

    /**
     * Solicita a permissão do Shizuku (abre o diálogo do Shizuku).
     * Retorna false se o Shizuku não estiver rodando ou se a chamada falhar.
     */
    fun requestPermission(): Boolean {
        return try {
            if (!Shizuku.pingBinder()) {
                updateState(State.NOT_RUNNING)
                return false
            }
            if (Shizuku.isPreV11() ||
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            ) {
                refreshState()
                return true
            }
            Shizuku.requestPermission(REQUEST_CODE_PERMISSION)
            true
        } catch (e: Throwable) {
            Log.w(TAG, "Falha ao solicitar permissão do Shizuku", e)
            false
        }
    }

    /**
     * Lança o Roblox no display informado usando privilégio do Shizuku.
     *
     * Deve ser chamado fora da main thread (é uma chamada binder síncrona).
     * Retorna null em caso de sucesso ou a mensagem de erro em caso de falha.
     */
    fun launchRobloxOnDisplay(context: Context, displayId: Int): String? {
        if (!isReady) return "Shizuku não está pronto (${state.name})"
        if (displayId <= 0) return "Display virtual inválido ($displayId)"

        val intent = buildRobloxIntent(context)
            ?: return "Roblox (com.roblox.client) não está instalado neste celular"

        val options = ActivityOptions.makeBasic()
        options.setLaunchDisplayId(displayId)
        val bundle = options.toBundle()

        return try {
            val resultCode = startActivityViaShizuku(intent, bundle)
            if (resultCode == 0) {
                Log.i(TAG, "Roblox lançado no display $displayId via Shizuku")
                null
            } else {
                "startActivity retornou código $resultCode"
            }
        } catch (e: Throwable) {
            val cause = if (e is InvocationTargetException) {
                e.targetException ?: e
            } else {
                e
            }
            Log.e(TAG, "Falha ao lançar Roblox no display $displayId via Shizuku", cause)
            cause.message ?: cause.toString()
        }
    }

    private fun buildRobloxIntent(context: Context): Intent? {
        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
        val explicit = Intent().apply {
            component = ComponentName(ROBLOX_PACKAGE, ROBLOX_SPLASH_ACTIVITY)
            addFlags(flags)
        }
        val resolved = try {
            context.packageManager.resolveActivity(explicit, PackageManager.MATCH_DEFAULT_ONLY)
        } catch (_: Exception) {
            null
        }
        if (resolved != null) return explicit

        val launchIntent = try {
            context.packageManager.getLaunchIntentForPackage(ROBLOX_PACKAGE)
        } catch (_: Exception) {
            null
        } ?: return null
        launchIntent.addFlags(flags)
        return launchIntent
    }

    private fun startActivityViaShizuku(intent: Intent, options: Bundle?): Int {
        val isQPlus = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val serviceName = if (isQPlus) "activity_task" else "activity"
        val binder: IBinder = SystemServiceHelper.getSystemService(serviceName)
        val proxy = createServiceProxy(
            stubClassName = if (isQPlus) {
                "android.app.IActivityTaskManager\$Stub"
            } else {
                "android.app.IActivityManager\$Stub"
            },
            binder = binder
        )

        val argsCandidates = ArrayList<Array<Any?>>(2)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+: startActivity ganhou callingFeatureId após callingPackage.
            argsCandidates.add(
                arrayOf(
                    null, CALLING_PACKAGE, null, intent, intent.type, null, null,
                    -1, 0, null, options
                )
            )
        }
        argsCandidates.add(
            arrayOf(
                null, CALLING_PACKAGE, intent, intent.type, null, null,
                -1, 0, null, options
            )
        )

        val proxyClass = proxy.javaClass
        for (args in argsCandidates) {
            val method = findStartActivityMethod(proxyClass, args.size) ?: continue
            try {
                val result = method.invoke(proxy, *args)
                return (result as? Int) ?: 0
            } catch (e: InvocationTargetException) {
                throw e
            } catch (_: NoSuchMethodException) {
                // tenta a próxima assinatura
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Assinatura startActivity(${args.size}) rejeitada: ${e.message}")
            }
        }
        throw NoSuchMethodException(
            "startActivity não encontrado em ${proxyClass.name} (API ${Build.VERSION.SDK_INT})"
        )
    }

    private fun createServiceProxy(stubClassName: String, binder: IBinder): Any {
        val wrapper = ShizukuBinderWrapper(binder)
        val stubClass = Class.forName(stubClassName)
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, wrapper)
    }

    private fun findStartActivityMethod(clazz: Class<*>, paramCount: Int): Method? {
        val seen = HashSet<String>()
        var current: Class<*>? = clazz
        while (current != null) {
            for (method in current.declaredMethods) {
                if (method.name != "startActivity") continue
                if (method.parameterTypes.size != paramCount) continue
                val key = method.toGenericString()
                if (!seen.add(key)) continue
                try {
                    method.isAccessible = true
                } catch (_: Exception) {
                }
                return method
            }
            current = current.superclass
        }
        for (method in clazz.methods) {
            if (method.name == "startActivity" && method.parameterTypes.size == paramCount) {
                return method
            }
        }
        return null
    }
}
