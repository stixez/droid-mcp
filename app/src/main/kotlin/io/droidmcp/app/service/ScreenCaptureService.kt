package io.droidmcp.app.service

import android.app.NotificationManager
import android.content.Intent
import android.media.projection.MediaProjection
import io.droidmcp.app.R
import io.droidmcp.app.appGraph
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.screenshot.DroidMcpCaptureService

/**
 * Holds the screen-capture token for `capture_screen` (the SDK's [DroidMcpCaptureService]), with
 * the app's notification, and re-checks permissions so Screenshots shows as on or off right away.
 */
class ScreenCaptureService : DroidMcpCaptureService() {

    override val smallIconRes: Int = R.drawable.ic_stat_server
    override val notificationTitle: String get() = Strings.get(R.string.service_capture_title)
    override val notificationText: String get() = Strings.get(R.string.service_capture_text)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Before the SDK's own channel setup, which then finds the channel and keeps its text.
        nameNotificationChannel(
            CHANNEL_ID,
            R.string.service_channel_capture_name,
            R.string.service_channel_capture_description,
            NotificationManager.IMPORTANCE_LOW,
        )
        return super.onStartCommand(intent, flags, startId)
    }

    override fun onProjectionStarted(projection: MediaProjection) {
        appGraph.permissions.refresh()
    }

    override fun onProjectionStopped() {
        appGraph.permissions.refresh()
    }
}
