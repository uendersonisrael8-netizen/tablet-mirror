package com.tabletmirror.host

import android.app.Application
import android.content.Context
import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.LSPass

/**
 * Application do host.
 *
 * Responsabilidades:
 *  - Liberar APIs ocultas do Android (hidden API bypass) para que a reflexão
 *    usada pela ponte do Shizuku consiga acessar IActivityTaskManager,
 *    IInputManager e MotionEvent.setDisplayId em Android 9+;
 *  - Inicializar os listeners do Shizuku (binder recebido/morto e resultado de
 *    permissão) antes de qualquer Activity ou Service usar a ponte.
 */
class TabletMirrorApp : Application() {

    companion object {
        private const val TAG = "TabletMirrorApp"
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                val ok = LSPass.setHiddenApiExemptions("")
                Log.i(TAG, "Hidden API bypass aplicado (exemptions=${if (ok) "ok" else "falhou"})")
            } catch (e: Throwable) {
                Log.w(TAG, "Falha ao aplicar Hidden API bypass", e)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ShizukuInputInjector.init(this)
        ShizukuBridge.init(this)
    }
}
