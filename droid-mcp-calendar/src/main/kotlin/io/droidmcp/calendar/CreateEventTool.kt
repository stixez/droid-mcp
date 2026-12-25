package io.droidmcp.calendar

import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import io.droidmcp.core.*
import io.droidmcp.core.support.CalendarSupport
import java.util.*

/**
 * Inserts a new event into `CalendarContract.Events` via `ContentResolver`. Requires
 * `WRITE_CALENDAR` and `READ_CALENDAR` (to look the calendar up). `start`/`end` are
 * parsed strictly as `yyyy-MM-dd HH:mm` (device timezone; impossible dates and trailing text are
 * rejected) and `end` must be after `start`. With `all_day` they are `yyyy-MM-dd` dates with an
 * exclusive end, as `read_calendar` and `update_event` use them. A `calendar_id` must name an
 * existing calendar the user can add events to. When `calendar_id` is omitted it falls back to the
 * primary calendar, else the first visible calendar with at least contributor access (see
 * [CalendarSupport.findWritableCalendarId]).
 *
 * `repeat` (with `repeat_interval`, `repeat_days`, and `repeat_until` or `repeat_count`) makes the
 * event recurring, see [Recurrence]. `reminder_minutes` adds an alert.
 *
 * Output: `event_id` (the inserted row id, may be null if the URI lacks a numeric segment), echoed
 * `title`, `start`, `end` and `all_day`, `recurrence_rule` (the stored `RRULE`; only when it repeats)
 * and `reminder_set` (only when a reminder was asked for; false if the event was created but the
 * calendar didn't take the reminder).
 */
class CreateEventTool(private val context: Context) : McpTool {

    override val name = "create_event"
    override val description = "Create a calendar event, timed or all-day, once or repeating, with an optional location, description and reminder. Returns the new event's id."
    override val parameters = listOf(
        ToolParameter("title", "Event title", ParameterType.STRING, required = true),
        ToolParameter("start", "Start date/time in YYYY-MM-DD HH:mm format (YYYY-MM-DD for all-day events)", ParameterType.STRING, required = true),
        ToolParameter("end", "End date/time in YYYY-MM-DD HH:mm format. For all-day events YYYY-MM-DD, the day after the last day. For repeating events, the end of the first occurrence.", ParameterType.STRING, required = true),
        ToolParameter("location", "Event location", ParameterType.STRING),
        ToolParameter("description", "Event description", ParameterType.STRING),
        ToolParameter("calendar_id", "Calendar ID from list_calendars. Defaults to the primary calendar.", ParameterType.INTEGER),
        ToolParameter("all_day", "Make it an all-day event. Default false.", ParameterType.BOOLEAN),
        ToolParameter("repeat", "How often it repeats. Leave out for an event that happens once. Monthly on the 29th to 31st skips shorter months.", ParameterType.STRING, enumValues = Recurrence.FREQUENCIES.keys.toList()),
        ToolParameter("repeat_interval", "Repeat every so many days, weeks, months or years, e.g. 2 with weekly for every other week. Default 1.", ParameterType.INTEGER, minimum = 1.0, maximum = Recurrence.MAX_INTERVAL.toDouble()),
        ToolParameter("repeat_days", "With weekly: comma-separated days, e.g. mon,wed. Must include the day of start. Default: the day of start.", ParameterType.STRING),
        ToolParameter("repeat_until", "Last day it may repeat on, YYYY-MM-DD. Without this or repeat_count it repeats forever.", ParameterType.STRING),
        ToolParameter("repeat_count", "How many times it happens in all, instead of repeat_until", ParameterType.INTEGER, minimum = 1.0, maximum = Recurrence.MAX_COUNT.toDouble()),
        ToolParameter("reminder_minutes", "Alert this many minutes before the start (0 = at the start, at most 4 weeks)", ParameterType.INTEGER, minimum = 0.0, maximum = MAX_REMINDER_MINUTES.toDouble()),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("event_id", nullable = true)
        string("title")
        string("start")
        string("end")
        boolean("all_day")
        string("recurrence_rule", "Only when it repeats, as an iCalendar RRULE", optional = true)
        boolean("reminder_set", "Only when a reminder was asked for", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val title = params["title"]?.toString()
            ?: return ToolResult.error("title is required")
        val startStr = params["start"]?.toString()
            ?: return ToolResult.error("start is required")
        val endStr = params["end"]?.toString()
            ?: return ToolResult.error("end is required")

        val allDay = params["all_day"]?.let { it as? Boolean ?: return ToolResult.error("all_day must be true or false") } ?: false

        val format = if (allDay) "YYYY-MM-DD (all-day)" else "YYYY-MM-DD HH:mm"
        val startMillis = CalendarUtils.parseEventTime(startStr, allDay)
            ?: return ToolResult.error("Invalid start '$startStr'. Use format: $format")
        val endMillis = CalendarUtils.parseEventTime(endStr, allDay)
            ?: return ToolResult.error("Invalid end '$endStr'. Use format: $format")
        if (endMillis <= startMillis) {
            return ToolResult.error(if (allDay) "end must be after start: for all-day events it is the day after the last day" else "end must be after start")
        }
        val rule = Recurrence.rule(
            repeat = params["repeat"]?.toString(),
            interval = intParam(params, "repeat_interval").getOrElse { return ToolResult.error(it.message.orEmpty()) },
            days = params["repeat_days"]?.toString(),
            until = params["repeat_until"]?.toString(),
            count = intParam(params, "repeat_count").getOrElse { return ToolResult.error(it.message.orEmpty()) },
            startMillis = startMillis,
            allDay = allDay,
        ).getOrElse { return ToolResult.error(it.message.orEmpty()) }
        val reminderMinutes = intParam(params, "reminder_minutes").getOrElse { return ToolResult.error(it.message.orEmpty()) }
        if (reminderMinutes != null && reminderMinutes !in 0..MAX_REMINDER_MINUTES) {
            return ToolResult.error("reminder_minutes must be 0-$MAX_REMINDER_MINUTES")
        }

        val requested = params["calendar_id"]
        val calendarId = if (requested == null) {
            CalendarSupport.findWritableCalendarId(context) ?: return ToolResult.error("No writable calendar found on device")
        } else {
            val id = CalendarUtils.parseId(requested) ?: return ToolResult.error("calendar_id must be a calendar id from list_calendars")
            // The provider accepts any id: the event would be stored but never shown or synced.
            val access = CalendarUtils.calendarAccessLevel(context, id) ?: return ToolResult.error("Calendar not found with ID: $id. Use list_calendars.")
            if (access < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
                return ToolResult.error("Calendar $id is read-only. Pick one from list_calendars with writable_only.")
            }
            id
        }

        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMillis)
            // A recurring event carries its length instead of an end; the provider refuses both.
            if (rule == null) {
                put(CalendarContract.Events.DTEND, endMillis)
            } else {
                put(CalendarContract.Events.DURATION, Recurrence.duration(startMillis, endMillis, allDay))
                put(CalendarContract.Events.RRULE, rule)
            }
            put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, if (allDay) CalendarUtils.UTC.id else TimeZone.getDefault().id)
            params["location"]?.toString()?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            params["description"]?.toString()?.let { put(CalendarContract.Events.DESCRIPTION, it) }
        }

        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: return ToolResult.error("Failed to create event")

        val eventId = uri.lastPathSegment?.toLongOrNull()

        return ToolResult.success(buildMap {
            put("event_id", eventId)
            put("title", title)
            put("start", startStr)
            put("end", endStr)
            put("all_day", allDay)
            rule?.let { put("recurrence_rule", it) }
            // The event exists by now, so a reminder that fails is reported, not turned into an error
            // that would make the caller create it again.
            reminderMinutes?.let { put("reminder_set", eventId != null && addReminder(eventId, it)) }
        })
    }

    private fun addReminder(eventId: Long, minutes: Int): Boolean = try {
        val values = ContentValues().apply {
            put(CalendarContract.Reminders.EVENT_ID, eventId)
            put(CalendarContract.Reminders.MINUTES, minutes)
            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
        }
        context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, values) != null
    } catch (_: Exception) {
        false
    }

    /** The whole number [name], null when absent; fails rather than ignoring something else. */
    private fun intParam(params: Map<String, Any>, name: String): Result<Int?> {
        val value = params[name] ?: return Result.success(null)
        val number = (value as? Number)?.toInt() ?: value.toString().trim().toIntOrNull()
        return if (number == null) Result.failure(IllegalArgumentException("$name must be a whole number")) else Result.success(number)
    }

    private companion object {
        /** What calendar apps offer at most: 4 weeks. */
        const val MAX_REMINDER_MINUTES = 40_320
    }
}
