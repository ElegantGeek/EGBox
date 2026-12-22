package dev.eg.box

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import com.termux.app.EgboxTermuxHooks
import dev.eg.box.core.Egbox
import dev.eg.box.ui.EgboxApp
import dev.eg.box.ui.EgboxDeckHolder

/** Host activity for the EGUI (Compose + Miuix) UI layer. */
class EgboxMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            EgboxApp()
            BackHandler(enabled = EgboxDeckHolder.canHandleBack) {
                EgboxDeckHolder.handleBack()
            }
        }
        try {
            if (!Egbox.isServerRunning(this)) Egbox.startServer(this)
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "auto start bridge failed", t)
        }
        // First launch: install the bundled (patched) Termux bootstrap so the terminal
        // and the container are ready without opening TermuxActivity first.
        try {
            EgboxTermuxHooks.installBootstrapIfNeeded(this) {
                Egbox.logEvent(this, "bootstrap.installed", "start", "Termux bootstrap files installed")
            }
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "bootstrap install failed", t)
        }
    }

    override fun onResume() {
        super.onResume()
        try {
            Egbox.onForegroundActivity(this)
        } catch (t: Throwable) {
            android.util.Log.e("EGBox", "onForegroundActivity failed", t)
        }
    }
}
