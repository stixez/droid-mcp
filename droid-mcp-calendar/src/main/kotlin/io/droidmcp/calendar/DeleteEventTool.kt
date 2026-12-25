package io.droidmcp.calendar

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult

/**
 * Deletes the `CalendarContract.Events` row identified by `event_id`. Requires `WRITE_CALENDAR`
 * (plus `READ_CALENDAR` for the lookup). For a recurring event the id names the whole series,
 * so **every occurrence is deleted**, unless `occurrence_start` names one: then only that one is
 * cancelled, through `Events.CONTENT_EXCEPTION_URI`, and the rest of the series stays.
 *
 * Errors when the event doesn't exist or is already marked deleted (so a repeated call reports
 * not-found rather than succeeding twice), or when its calendar is read-only
 * (`CALENDAR_ACCESS_LEVEL` below `CAL_ACCESS_CONTRIBUTOR`). On a synced calendar the provider
 * marks the row `DELETED` and the sync adapter removes it on its next sync.
 *
 * Output: `event_id`, `deleted` (true), the deleted event's `title`, `was_recurring`, and
 * `occurrence_start` when a single occurrence was deleted.
 */
class DeleteEventTool(private val context: Context) : McpTool {

    override val name = "delete_event"
    override val description = "Delete a calendar event by ID. For a recurring event this deletes the entire series, " +
        "unless you pass occurrence_start to delete just one occurrence."
    override val parameters = listOf(
        ToolParameter("event_id", "ID of the event to delete (the `id` from read_calendar or search_events)", ParameterType.INTEGER, required = true, minimum = 1.0),
        ToolParameter("occurrence_start", "For a recurring event: delete only the occurrence with this `start`, as read_calendar returns it (YYYY-MM-DD HH:mm)", ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(destructiveHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("event_id")
        boolean("deleted")
        string("title", nullable = true)
        boolean("was_recurring")
        string("occurrence_start", "Only when a single occurrence was deleted", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val eventId = CalendarUtils.parseId(params["event_id"])
            ?: return ToolResult.error("event_id is required and must be a positive number")

        val event = CalendarUtils.findEvent(context, eventId)
            ?: return ToolResult.error("Event not found with ID: $eventId")
        if (event.accessLevel < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
            return ToolResult.error("Event $eventId is in a read-only calendar and cannot be deleted")
        }

        params["occurrence_start"]?.let { return deleteOccurrence(event, it.toString()) }

        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val rows = try {
            context.contentResolver.delete(uri, null, null)
        } catch (e: Exception) {
            return ToolResult.error("Failed to delete event $eventId: ${e.message}")
        }
        if (rows == 0) return ToolResult.error("Failed to delete event $eventId")

        return ToolResult.success(mapOf(
            "event_id" to eventId,
            "deleted" to true,
            "title" to event.title,
            "was_recurring" to event.recurring,
        ))
    }

    private fun deleteOccurrence(event: EventSnapshot, start: String): ToolResult {
        if (!event.recurring) {
            return ToolResult.error("Event ${event.id} is not recurring. Leave out occurrence_start to delete it.")
        }
        val wanted = CalendarUtils.parseEventTime(start, event.allDay)
            ?: return ToolResult.error("Invalid occurrence_start '$start'. Use the start from read_calendar, YYYY-MM-DD HH:mm")
        val begin = findOccurrence(event.id, wanted)
            ?: return ToolResult.error("Event ${event.id} has no occurrence that starts at $start. Use the start from read_calendar.")

        val values = ContentValues().apply {
            put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, begin)
            put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
        }
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, event.id)
        try {
            context.contentResolver.insert(uri, values)
        } catch (e: Exception) {
            return ToolResult.error("Failed to delete the occurrence: ${e.message}")
        }
        // The provider reports some refusals only in its log, so look whether it is gone.
        if (findOccurrence(event.id, begin) != null) {
            return ToolResult.error("Failed to delete the occurrence of event ${event.id} at $start")
        }
        return ToolResult.success(mapOf(
            "event_id" to event.id,
            "deleted" to true,
            "title" to event.title,
            "was_recurring" to true,
            "occurrence_start" to CalendarUtils.formatTime(begin, event.allDay),
        ))
    }

    /** The exact begin of the occurrence of [eventId] in the minute that starts at [minuteStart], or null. */
    private fun findOccurrence(eventId: Long, minuteStart: Long): Long? {
        val minute = minuteStart - Math.floorMod(minuteStart, MINUTE_MILLIS)
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, minute)
            ContentUris.appendId(it, minute + MINUTE_MILLIS)
        }.build()
        context.contentResolver.query(
            uri, arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN), null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val begin = cursor.getLong(1)
                if (cursor.getLong(0) == eventId && begin in minute until minute + MINUTE_MILLIS) return begin
            }
        }
        return null
    }

    private companion object {
        const val MINUTE_MILLIS = 60_000L
    }
}
