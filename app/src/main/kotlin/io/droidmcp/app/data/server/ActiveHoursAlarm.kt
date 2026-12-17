package io.droidmcp.app.data.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.droidmcp.app.appGraph
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Wakes the app when the active hours start or end, so a sleeping phone still pauses and resumes
 * on time. An inexact alarm that may fire while idle: it needs no permission, and Android may
 * deliver it a few minutes late in deep sleep. The server's own timer covers an awake phone.
 */
object ActiveHoursAlarm {
    fun set(context: Context, at: LocalDateTime) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        val millis = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        runCatching { alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, intent(context)) }
    }

    fun cancel(context: Context) {
        context.getSystemService(AlarmManager::class.java)?.cancel(intent(context))
    }

    private fun intent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, ActiveHoursReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

/** Receives [ActiveHoursAlarm]; the server controller pauses or resumes as the hours say. */
class ActiveHoursReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        context.appGraph.server.onActiveHoursAlarm()
    }
}
