package io.droidmcp.calendar

import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import io.droidmcp.core.*
import io.droidmcp.core.support.CalendarSupport
import io.droidmcp.core.support.StrictDates
import java.util.*

/**
 * Inserts a new event into `CalendarContract.Events` via `ContentResolver`. Requires
 * `WRITE_CALENDAR` and `READ_CALENDAR` (to look the calendar up). `start`/`end` are
 * parsed strictly as `yyyy-MM-dd HH:mm` (device timezone; impossible dates and trailing text are
 * rejected) and `end` must be after `start`. A `calendar_id` must name an existing calendar the user
 * can add events to. When `calendar_id` is omitted it falls back to the
 * primary calendar, else the first visible calendar with at least contributor access (see
 * [CalendarSupport.findWritableCalendarId]). Output: `event_id` (the inserted row id, may be null if the URI
 * lacks a numeric segment), plus echoed `title`, `start`, and `end`.
 */
class CreateEventTool(private val context: Context) : McpTool {

    override val name = "create_event"
    override val description = "Create a calendar event with a title, start and end time, and optional location and description. Returns the new event's id."
    override val parameters = listOf(
        ToolParameter("title", "Event title", ParameterType.STRING, required = true),
        ToolParameter("start", "Start date/time in YYYY-MM-DD HH:mm format", ParameterType.STRING, required = true),
        ToolParameter("end", "End date/time in YYYY-MM-DD HH:mm format", ParameterType.STRING, required = true),
        ToolParameter("location", "Event location", ParameterType.STRING),
        ToolParameter("description", "Event description", ParameterType.STRING),
        ToolParameter("calendar_id", "Calendar ID from list_calendars. Defaults to the primary calendar.", ParameterType.INTEGER),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("event_id", nullable = true)
        string("title")
        string("start")
        string("end")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val title = params["title"]?.toString()
            ?: return ToolResult.error("title is required")
        val startStr = params["start"]?.toString()
            ?: return ToolResult.error("start is required")
        val endStr = params["end"]?.toString()
            ?: return ToolResult.error("end is required")

        val startMillis = StrictDates.parse("yyyy-MM-dd HH:mm", startStr)?.time
            ?: return ToolResult.error("Invalid start '$startStr'. Use format: YYYY-MM-DD HH:mm")
        val endMillis = StrictDates.parse("yyyy-MM-dd HH:mm", endStr)?.time
            ?: return ToolResult.error("Invalid end '$endStr'. Use format: YYYY-MM-DD HH:mm")
        if (endMillis <= startMillis) {
            return ToolResult.error("end must be after start")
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
            put(CalendarContract.Events.DTEND, endMillis)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            params["location"]?.toString()?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
            params["description"]?.toString()?.let { put(CalendarContract.Events.DESCRIPTION, it) }
        }

        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: return ToolResult.error("Failed to create event")

        val eventId = uri.lastPathSegment?.toLongOrNull()

        return ToolResult.success(mapOf(
            "event_id" to eventId,
            "title" to title,
            "start" to startStr,
            "end" to endStr,
        ))
    }
}
