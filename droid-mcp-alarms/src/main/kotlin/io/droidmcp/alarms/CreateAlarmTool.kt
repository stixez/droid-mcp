package io.droidmcp.alarms

import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.support.ActivityLaunch
import java.util.Calendar

/**
 * Creates a clock alarm by firing an [AlarmClock.ACTION_SET_ALARM] intent at the system clock app
 * (with `EXTRA_SKIP_UI`, so no UI is shown). Optional `message` label and `days` (comma-separated
 * `mon`..`sun`) for a repeating alarm; omit `days` for a one-time alarm.
 *
 * On Android 10+ the intent can only be delivered while the host app is in the foreground or
 * holds `SYSTEM_ALERT_WINDOW`; otherwise the platform silently blocks the launch, so the tool
 * returns an error up front (see [ActivityLaunch.canStartActivity]).
 *
 * Requires the `com.android.alarm.permission.SET_ALARM` permission (declared in the manifest;
 * a normal install-time permission). Listing existing alarms is not possible via any standard API;
 * [GetNextAlarmTool] reports only the next one.
 *
 * Result keys: `success`, `hour`, `minute`, `message`, `days`.
 */
class CreateAlarmTool(private val context: Context) : McpTool {

    override val name = "create_alarm"
    override val description = "Set an alarm in the clock app at a time of day, optionally repeating on given weekdays. Android has no API to list alarms; get_next_alarm shows only the next one."
    override val parameters = listOf(
        ToolParameter("hour", "Hour of the alarm (0-23)", ParameterType.INTEGER, required = true, minimum = 0.0, maximum = 23.0),
        ToolParameter("minute", "Minute of the alarm (0-59)", ParameterType.INTEGER, required = true, minimum = 0.0, maximum = 59.0),
        ToolParameter("message", "Label/message for the alarm", ParameterType.STRING),
        ToolParameter("days", "Comma-separated days to repeat (e.g. mon,tue,wed, or full English names). Leave empty for one-time alarm.", ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        integer("hour")
        integer("minute")
        string("message")
        string("days", "Days it repeats on, e.g. mon,tue; empty for a one-time alarm")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val hour = (params["hour"] as? Number)?.toInt()
            ?: return ToolResult.error("hour is required")
        val minute = (params["minute"] as? Number)?.toInt()
            ?: return ToolResult.error("minute is required")

        if (hour !in 0..23) return ToolResult.error("hour must be 0-23")
        if (minute !in 0..59) return ToolResult.error("minute must be 0-59")

        val message = params["message"]?.toString()
        val days = parseDays(params["days"]?.toString().orEmpty())
            .getOrElse { return ToolResult.error(it.message ?: "Invalid days") }

        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            if (message != null) putExtra(AlarmClock.EXTRA_MESSAGE, message)
            if (days.isNotEmpty()) putExtra(AlarmClock.EXTRA_DAYS, ArrayList(days.map { it.calendarDay }))
        }

        // On API 29+ a background startActivity is silently dropped — fail loudly instead of
        // reporting success for an alarm that was never set.
        if (!ActivityLaunch.canStartActivity(context)) {
            return ToolResult.error(AlarmsUtils.BACKGROUND_LAUNCH_ERROR)
        }

        return try {
            context.startActivity(intent)
            ToolResult.success(mapOf(
                "success" to true,
                "hour" to hour,
                "minute" to minute,
                "message" to (message ?: ""),
                "days" to days.joinToString(",") { it.short },
            ))
        } catch (e: Exception) {
            ToolResult.error("Failed to create alarm: ${e.message}")
        }
    }
}

/** A weekday as `days` takes it: [short] (`mon`) or [full] (`monday`). */
internal enum class AlarmDay(val full: String, val calendarDay: Int) {
    MON("monday", Calendar.MONDAY),
    TUE("tuesday", Calendar.TUESDAY),
    WED("wednesday", Calendar.WEDNESDAY),
    THU("thursday", Calendar.THURSDAY),
    FRI("friday", Calendar.FRIDAY),
    SAT("saturday", Calendar.SATURDAY),
    SUN("sunday", Calendar.SUNDAY);

    val short: String get() = name.lowercase()
}

/**
 * Pure: the days in [value], comma-separated, Monday first without repeats; empty when it is blank.
 * Fails on a day it doesn't know: dropping it would set an alarm for fewer days, or a one-time one.
 */
internal fun parseDays(value: String): Result<List<AlarmDay>> {
    val names = value.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    val days = names.map { name ->
        AlarmDay.entries.firstOrNull { name == it.short || name == it.full }
            ?: return Result.failure(IllegalArgumentException("Unknown day '$name'. Use: ${AlarmDay.entries.joinToString { it.short }}"))
    }
    return Result.success(days.distinct().sorted())
}
