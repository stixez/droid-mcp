package io.droidmcp.app

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.widget.Toast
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
            shared?.let { share -> { confirm, onProgress -> receiver.receive(share, { names -> appGraph.confirmations.whileAsking { confirm(names) } }, onProgress) } }
        // The screen may ask whether to save something, so nothing may cover the question.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) window.setHideOverlayWindows(true)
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

    /** Before Android 12 overlays can't be hidden: no answering a question that one covers, even in part. */
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val covered = event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0
        if (!covered || !appGraph.confirmations.hasPending()) return super.dispatchTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) Toast.makeText(this, R.string.shared_unsure_covered, Toast.LENGTH_LONG).show()
        return true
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
        /** `MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED`, set from Android 10 on. */
        const val FLAG_WINDOW_IS_PARTIALLY_OBSCURED = 0x2
        val ACTIONS = setOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)
    }
}
