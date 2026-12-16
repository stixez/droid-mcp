package io.droidmcp.app.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import io.droidmcp.app.MainActivity
import io.droidmcp.app.R

/**
 * "Tap to resume" after a pause that only opening the app can end: Android hid the Wi-Fi name
 * from the app in the background, so trusted Wi-Fi can't tell where the phone is. Opening the app
 * reads the name again and the server resumes on its own. Separate from the quiet server
 * notification, so it can make a sound once.
 */
object PausedAlert {

    private const val CHANNEL_ID = "droid_mcp_server_alerts"
    private const val NOTIFICATION_ID = 0x5e7a

    fun show(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Server paused", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "When the server pauses until you open the app"
                },
            )
        }
        val open = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle("droid-mcp paused")
            .setContentText("Tap to check this Wi-Fi and resume.")
            .setStyle(
                NotificationCompat.BigTextStyle().bigText(
                    "Android hid the Wi-Fi name while droid-mcp was in the background, so it can't tell " +
                        "whether this network is trusted. Tap to check it; the server resumes on a trusted Wi-Fi.",
                ),
            )
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .build()
        // Without notification permission there's nothing to show; the server notification still says it's paused.
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }
}
