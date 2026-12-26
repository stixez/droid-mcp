package io.droidmcp.app.data.update

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import io.droidmcp.app.R
import io.droidmcp.app.appGraph
import io.droidmcp.app.service.nameNotificationChannel
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.notification.NotificationHistory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tells the user a new version is out with a notification, for when the app isn't open to show
 * Home's banner. Tapping it opens the release page. Nothing shows without notification access.
 */
object UpdateNotification {
    private const val CHANNEL_ID = "droid_mcp_updates"
    private const val ID = 4_201

    fun show(context: Context, version: String) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return
        context.nameNotificationChannel(CHANNEL_ID, R.string.update_channel, R.string.update_channel_description, NotificationManager.IMPORTANCE_DEFAULT)
        val open = PendingIntent.getActivity(
            context,
            ID,
            Intent(Intent.ACTION_VIEW, UpdateChecker.RELEASES_URL.toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(Strings.get(R.string.update_notification_title, version))
            .setContentText(Strings.get(R.string.update_notification_text))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            manager.notify(ID, notification)
        } catch (_: SecurityException) {
            // Access was taken away between the check and now.
        }
    }
}

/**
 * Checks for updates about once a day even when the app isn't opened: an inexact repeating alarm
 * that doesn't wake the phone. Set again on every app start and boot, since alarms don't survive
 * a reboot; [UpdateChecker.checkIfDue] keeps it to once a day whatever triggers it.
 */
object UpdateAlarm {
    fun schedule(context: Context) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val intent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, UpdateCheckReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        runCatching {
            alarms.setInexactRepeating(
                AlarmManager.RTC,
                System.currentTimeMillis() + AlarmManager.INTERVAL_HOUR,
                AlarmManager.INTERVAL_HALF_DAY,
                intent,
            )
        }
    }
}

/**
 * Receives [UpdateAlarm]: checks if a day has passed, and notifies about a new version. Also deletes
 * shared items and kept notifications past their time, which nothing else does while nobody looks
 * at them.
 */
class UpdateCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = context.appGraph
        val pending = goAsync()
        graph.appScope.launch {
            try {
                runCatching { graph.shared.deleteExpired() }
                withContext(Dispatchers.IO) { runCatching { NotificationHistory.deleteExpired() } }
                graph.updates.checkIfDue()
            } finally {
                pending.finish()
            }
        }
    }
}
