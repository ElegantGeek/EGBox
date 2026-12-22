package dev.eg.box

import com.termux.app.TermuxApplication
import dev.eg.box.core.Egbox

/**
 * EGBox Application: keeps all of TermuxApplication's initialisation (shared prefs,
 * crash handler, shell manager) and wires the EGBox core (EGLC log, EGK keep-alive).
 */
class EgboxApplication : TermuxApplication() {
    override fun onCreate() {
        super.onCreate()
        try {
            Egbox.init(this)
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "Egbox.init failed", t)
        }
    }
}
