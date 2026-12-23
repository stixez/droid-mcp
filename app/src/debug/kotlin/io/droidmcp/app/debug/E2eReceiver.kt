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
 * Debug and `minified` test builds only: sets the server's token and scheme, switches it to USB only (reached through
 * `adb forward`, so the emulator's Wi-Fi and its trust don't matter) and (re)starts it, for the
 * end-to-end test in `scripts/e2e`. Only the shell can send it (the manifest requires `DUMP`):
 *
 * ```
 * adb shell am broadcast -n io.droidmcp.app.debug/io.droidmcp.app.debug.E2eReceiver \
 *     --es token <32+ characters> --ez tls true --ez unattended true
 * ```
 *
 * `unattended` allows file changes and turns off "Ask before risky actions", since nobody is there
 * to answer. Without it both keep their settings. `--ez done true` (no token needed) stops the server
 * and sets both back to their defaults: no file changes, and asking.
 *
 * Android only lets the app start its foreground service while it's in front, so open the app first.
 */
class E2eReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.getBooleanExtra("done", false)) return finish(context)
        val token = intent.getStringExtra("token")?.takeIf { it.length >= MIN_TOKEN } ?: return
        val tls = intent.getBooleanExtra("tls", false)
        val unattended = intent.getBooleanExtra("unattended", false)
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
                        allowFileWrites = unattended || s.allowFileWrites,
                        confirmRiskyCalls = !unattended && s.confirmRiskyCalls,
                    )
                }
                graph.server.restart()
            } finally {
                pending.finish()
            }
        }
    }

    private fun finish(context: Context) {
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val graph = context.appGraph
                graph.settings.update { it.copy(allowFileWrites = false, confirmRiskyCalls = true) }
                graph.server.stop()
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val MIN_TOKEN = 32
    }
}
