package io.droidmcp.app.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.droidmcp.app.appGraph
import io.droidmcp.app.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Debug builds only: sets the server's token and scheme, switches it to USB only (reached through
 * `adb forward`, so the emulator's Wi-Fi and its trust don't matter) and (re)starts it, for the
 * end-to-end test in `scripts/e2e`. Only the shell can send it (the manifest requires `DUMP`):
 *
 * ```
 * adb shell am broadcast -n io.droidmcp.app.debug/io.droidmcp.app.debug.E2eReceiver \
 *     --es token <32+ characters> --ez tls true
 * ```
 *
 * Android only lets the app start its foreground service while it's in front, so open the app first.
 */
class E2eReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val token = intent.getStringExtra("token")?.takeIf { it.length >= MIN_TOKEN } ?: return
        val tls = intent.getBooleanExtra("tls", false)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val graph = context.appGraph
                // Default ports, and nothing that could pause or stop it mid-run.
                graph.settings.update { s ->
                    s.copy(
                        token = token,
                        tlsEnabled = tls,
                        usbOnly = true,
                        port = AppSettings.DEFAULT_PORT,
                        activeHoursEnabled = false,
                        idleStopMinutes = 0,
                    )
                }
                graph.server.restart()
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val MIN_TOKEN = 32
    }
}
