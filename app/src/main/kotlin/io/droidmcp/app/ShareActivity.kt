package io.droidmcp.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.lifecycle.viewmodel.compose.viewModel
import io.droidmcp.app.data.update.UpdateAlarm
import io.droidmcp.app.feature.shared.SharedRoute
import io.droidmcp.app.feature.shared.SharedViewModel
import io.droidmcp.app.ui.theme.ActivityTheme
import io.droidmcp.share.ShareProgress
import io.droidmcp.share.ShareReceiver
import io.droidmcp.share.ShareResult

/**
 * droid-mcp in the Share menu of other apps. Saves what was shared for the computers to fetch, and
 * shows it. Exported, so any app can start it: [ShareReceiver] decides what it reads.
 */
class ShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Once per share: Android brings the same intent again after it ended the app in the
        // background, and when the user comes back from the recent apps.
        val fresh = savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0
        val shared = intent.takeIf { fresh && it.action in ACTIONS }
        val receiver = ShareReceiver(applicationContext)
        val receive: (suspend (suspend (List<String>) -> Boolean, (ShareProgress) -> Unit) -> ShareResult)? =
            shared?.let { share -> { confirm, onProgress -> receiver.receive(share, confirm, onProgress) } }
        // The screen may ask whether to save something: no tapping "Save" through another app's window.
        window.decorView.filterTouchesWhenObscured = true
        setContent {
            ActivityTheme(appGraph.settings.settings) {
                Surface(color = MaterialTheme.colorScheme.surface) {
                    SharedRoute(
                        viewModel = viewModel { SharedViewModel(appGraph.shared, appGraph.server, receive) },
                        onBack = ::finish,
                        modifier = Modifier.windowInsetsPadding(WindowInsets.navigationBars),
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // Deletes what is past its time, also if the app itself is never opened.
        UpdateAlarm.schedule(this)
    }

    override fun onResume() {
        super.onResume()
        appGraph.onShareScreenShown()
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)
    }
}
