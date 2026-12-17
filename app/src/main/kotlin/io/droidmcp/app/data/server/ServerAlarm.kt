package io.droidmcp.app.data.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.droidmcp.app.appGraph

/**
 * Wakes the app for the server's timers, so a sleeping phone still pauses, resumes or stops on
 * time: [Kind.ActiveHours] at each active-hours boundary, [Kind.IdleStop] when "Stop when unused"
 * runs out. Inexact alarms that may fire while idle: they need no permission, and Android may
 * deliver them a few minutes late in deep sleep. The server's own timers cover an awake phone.
 */
object ServerAlarm {
    enum class Kind { ActiveHours, IdleStop }

    /** At wall-clock [epochMillis] (active hours follow the clock). */
    fun setAt(context: Context, kind: Kind, epochMillis: Long) = set(context, kind, AlarmManager.RTC_WAKEUP, epochMillis)

    /** At [elapsedMillis] of `SystemClock.elapsedRealtime()`, which keeps counting in sleep. */
    fun setElapsed(context: Context, kind: Kind, elapsedMillis: Long) =
        set(context, kind, AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedMillis)

    fun cancel(context: Context, kind: Kind) {
        context.getSystemService(AlarmManager::class.java)?.cancel(intent(context, kind))
    }

    private fun set(context: Context, kind: Kind, type: Int, at: Long) {
        val alarms = context.getSystemService(AlarmManager::class.java) ?: return
        runCatching { alarms.setAndAllowWhileIdle(type, at, intent(context, kind)) }
    }

    private fun intent(context: Context, kind: Kind): PendingIntent = PendingIntent.getBroadcast(
        context,
        kind.ordinal,
        Intent(context, ServerAlarmReceiver::class.java).putExtra(EXTRA_KIND, kind.name),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    internal const val EXTRA_KIND = "kind"
}

/** Receives [ServerAlarm]; the server controller checks the hours or the idle time again. */
class ServerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kind = intent.getStringExtra(ServerAlarm.EXTRA_KIND)
            ?.let { name -> ServerAlarm.Kind.entries.firstOrNull { it.name == name } } ?: return
        context.appGraph.server.onAlarm(kind)
    }
}
