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
import java.util.TimeZone

/**
 * Updates an existing `CalendarContract.Events` row identified by `event_id`, writing only the
 * fields the caller supplies. Requires `WRITE_CALENDAR` (plus `READ_CALENDAR` for the lookup).
 *
 * Errors when the event doesn't exist (or is already marked deleted), when its calendar is
 * read-only (`CALENDAR_ACCESS_LEVEL` below `CAL_ACCESS_CONTRIBUTOR`), or when no updatable field
 * is given. Times are parsed strictly like [CreateEventTool] (`yyyy-MM-dd HH:mm`, device
 * timezone); all-day events take `yyyy-MM-dd` at UTC midnight with an exclusive end, matching
 * what `read_calendar` returns. When only one of `start`/`end` is given, `end > start` is checked
 * against the event's stored other side (see [CalendarUtils.resolveTimeUpdate]). Changing
 * `all_day` needs both `start` and `end`.
 *
 * Recurring events: `occurrence_start` names one occurrence, and everything passed then changes only
 * that one, through `Events.CONTENT_EXCEPTION_URI`. It becomes an event of its own, whose id is
 * returned as `occurrence_event_id`. Without it, text and reminder changes apply to the whole
 * series, `repeat` (with the other `repeat_*`) replaces how it repeats, and `repeat_until` or
 * `repeat_count` alone changes when it ends. The times of a whole series can't be changed: its start
 * is that of the first occurrence, often long past, so moving it would rewrite what already happened.
 *
 * Occurrences changed on their own stay when the series changes; `changed_occurrences` lists those
 * after the new end, or the upcoming ones when the change is more than another `repeat_until`.
 *
 * `reminder_minutes` replaces the event's alerts with one, or removes them with -1.
 *
 * Output: `event_id`, `updated_fields` (the parameter names that were written), and the event's (or
 * the occurrence's) resulting `title`, `start`, `end` (`yyyy-MM-dd HH:mm`, UTC for all-day events;
 * `end` is null for a whole series) and `all_day`; `occurrence_event_id`, `recurrence_rule`,
 * `changed_occurrences` and `reminder_set` only when those were changed.
 */
class UpdateEventTool(private val context: Context) : McpTool {

    override val name = "update_event"
    override val description = "Update an existing calendar event by ID: text, times, reminder or how it repeats. Only the fields you pass are changed. " +
        "For all-day events use YYYY-MM-DD dates with an exclusive end (the day after the last day). " +
        "For a recurring event, pass occurrence_start to change just one occurrence, times included. Without it the change applies to the whole series, " +
        "whose times cannot be changed."
    override val parameters = listOf(
        ToolParameter("event_id", "ID of the event to update (the `id` from read_calendar or search_events)", ParameterType.INTEGER, required = true, minimum = 1.0),
        ToolParameter("title", "New event title", ParameterType.STRING),
        ToolParameter("description", "New event description (empty string clears it)", ParameterType.STRING),
        ToolParameter("location", "New event location (empty string clears it)", ParameterType.STRING),
        ToolParameter("start", "New start in YYYY-MM-DD HH:mm format (YYYY-MM-DD for all-day events)", ParameterType.STRING),
        ToolParameter("end", "New end in YYYY-MM-DD HH:mm format (YYYY-MM-DD for all-day events, exclusive)", ParameterType.STRING),
        ToolParameter("all_day", "Make the event all-day (true) or timed (false). Changing it requires both start and end.", ParameterType.BOOLEAN),
        ToolParameter("occurrence_start", "For a recurring event: change only the occurrence with this `start`, as read_calendar returns it (YYYY-MM-DD HH:mm)", ParameterType.STRING),
        ToolParameter("repeat", "Make the event repeat, or replace how it repeats; pass the other repeat_ parameters along with it, since the old ones are dropped", ParameterType.STRING, enumValues = Recurrence.FREQUENCIES.keys.toList()),
        ToolParameter("repeat_interval", "With repeat: every so many days, weeks, months or years. Default 1.", ParameterType.INTEGER, minimum = 1.0, maximum = Recurrence.MAX_INTERVAL.toDouble()),
        ToolParameter("repeat_days", "With repeat weekly: comma-separated days, e.g. mon,wed. Must include the day the event starts on.", ParameterType.STRING),
        ToolParameter("repeat_until", "Last day it may repeat on, YYYY-MM-DD. Without repeat, this only changes when a recurring event ends.", ParameterType.STRING),
        ToolParameter("repeat_count", "How many times it happens in all, counted from the first, instead of repeat_until", ParameterType.INTEGER, minimum = 1.0, maximum = Recurrence.MAX_COUNT.toDouble()),
        ToolParameter("reminder_minutes", "Alert this many minutes before the start instead of the current reminders (0 = at the start, at most 4 weeks). -1 removes them.", ParameterType.INTEGER, minimum = NO_REMINDER.toDouble(), maximum = CalendarUtils.MAX_REMINDER_MINUTES.toDouble()),
    )
    override val annotations = ToolAnnotations(destructiveHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("event_id")
        arrayOf("updated_fields", OutputSchema.string())
        string("title", nullable = true)
        string("start")
        string("end", nullable = true)
        boolean("all_day")
        integer("occurrence_event_id", "Only when one occurrence was changed: it now has this id of its own", optional = true)
        string("recurrence_rule", "Only when how it repeats was changed, as an iCalendar RRULE", optional = true)
        array(
            "changed_occurrences",
            "Only when a series was changed: occurrences that were changed on their own before and stay in the calendar, though the series may no longer include them. Delete those that shouldn't with delete_event.",
            optional = true,
        ) {
            integer("event_id")
            string("title", nullable = true)
            string("start")
        }
        boolean("reminder_set", "Only with reminder_minutes; false if the calendar refused that part", optional = true)
    }

    /** What the caller asked for, checked as far as possible without the event. */
    private class Request(params: Map<String, Any>, val allDay: Boolean?, val interval: Int?, val count: Int?, val reminder: Int?) {
        val title = params["title"]?.toString()
        val description = params["description"]?.toString()
        val location = params["location"]?.toString()
        val start = params["start"]?.toString()
        val end = params["end"]?.toString()
        val repeat = params["repeat"]?.toString()
        val days = params["repeat_days"]?.toString()
        val until = params["repeat_until"]?.toString()
        val fields = FIELDS.filter { params[it] != null }
        val changesRepeat = fields.any { it.startsWith("repeat") }

        fun putTexts(values: ContentValues) {
            title?.let { values.put(CalendarContract.Events.TITLE, it) }
            description?.let { values.put(CalendarContract.Events.DESCRIPTION, it) }
            location?.let { values.put(CalendarContract.Events.EVENT_LOCATION, it) }
        }
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val eventId = CalendarUtils.parseId(params["event_id"])
            ?: return ToolResult.error("event_id is required and must be a positive number")
        val request = Request(
            params,
            allDay = params["all_day"]?.let { it as? Boolean ?: return ToolResult.error("all_day must be true or false") },
            interval = CalendarUtils.intParam(params, "repeat_interval").getOrElse { return ToolResult.error(it.message.orEmpty()) },
            count = CalendarUtils.intParam(params, "repeat_count").getOrElse { return ToolResult.error(it.message.orEmpty()) },
            reminder = CalendarUtils.intParam(params, "reminder_minutes").getOrElse { return ToolResult.error(it.message.orEmpty()) },
        )
        if (request.fields.isEmpty()) return ToolResult.error("Nothing to update: pass at least one of ${FIELDS.joinToString()}")
        if (request.title != null && request.title.isBlank()) return ToolResult.error("title must not be blank")
        if (request.reminder != null && request.reminder !in NO_REMINDER..CalendarUtils.MAX_REMINDER_MINUTES) {
            return ToolResult.error("reminder_minutes must be 0-${CalendarUtils.MAX_REMINDER_MINUTES}, or $NO_REMINDER to remove the reminders")
        }

        val event = CalendarUtils.findEvent(context, eventId)
            ?: return ToolResult.error("Event not found with ID: $eventId")
        if (event.accessLevel < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) {
            return ToolResult.error("Event $eventId is in a read-only calendar and cannot be modified")
        }
        val occurrenceStart = params["occurrence_start"]?.toString()
        return if (occurrenceStart != null) updateOccurrence(event, occurrenceStart, request) else updateEvent(event, request)
    }

    private fun updateEvent(event: EventSnapshot, request: Request): ToolResult {
        val timeUpdate = CalendarUtils.resolveTimeUpdate(
            currentStart = event.dtStart,
            currentEnd = event.dtEnd,
            currentAllDay = event.allDay,
            start = request.start,
            end = request.end,
            allDay = request.allDay,
        )
        if (timeUpdate is TimeUpdate.Invalid && !event.recurring) return ToolResult.error(timeUpdate.message)
        if (timeUpdate !is TimeUpdate.Unchanged && event.recurring) {
            return ToolResult.error(
                "Changing the times of a whole recurring event is not supported. Pass occurrence_start to move one occurrence. " +
                    "To move all from some day on, end this event with repeat_until and create a new one.",
            )
        }
        val changed = timeUpdate as? TimeUpdate.Changed
        val start = changed?.startMillis ?: event.dtStart
        val end = if (changed != null) changed.endMillis else event.dtEnd
        val allDay = changed?.allDay ?: event.allDay
        // A timed event switched back from all-day gets the device zone its times were parsed in.
        val timeZone = if (event.allDay && !allDay) TimeZone.getDefault() else event.timeZone
        val rule = if (request.changesRepeat) {
            newRule(event, request, start, allDay, timeZone).getOrElse { return ToolResult.error(it.message.orEmpty()) }
        } else {
            null
        }

        val values = ContentValues().apply {
            request.putTexts(this)
            if (changed != null) {
                put(CalendarContract.Events.DTSTART, start)
                put(CalendarContract.Events.DTEND, end)
                put(CalendarContract.Events.ALL_DAY, if (allDay) 1 else 0)
                // The provider requires UTC for all-day events.
                if (allDay) {
                    put(CalendarContract.Events.EVENT_TIMEZONE, CalendarUtils.UTC.id)
                } else if (event.allDay) {
                    put(CalendarContract.Events.EVENT_TIMEZONE, timeZone.id)
                }
            }
            if (rule != null) {
                put(CalendarContract.Events.RRULE, rule)
                // Even when it stays the same: without it the provider keeps showing the old occurrences.
                put(CalendarContract.Events.DTSTART, start)
                if (!event.recurring) {
                    if (end == null) return ToolResult.error("The event has no stored end time; provide start and end as well")
                    // A recurring event carries its length instead of an end; the provider refuses both.
                    put(CalendarContract.Events.DURATION, Recurrence.duration(start, end, allDay))
                    putNull(CalendarContract.Events.DTEND)
                }
            }
        }

        // A reminder lives in its own table, and all_day equal to the stored value leaves nothing to write.
        if (values.size() > 0) {
            val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, event.id)
            val rows = try {
                context.contentResolver.update(uri, values, null, null)
            } catch (e: Exception) {
                return ToolResult.error("Failed to update event ${event.id}: ${e.message}")
            }
            if (rows == 0) return ToolResult.error("Failed to update event ${event.id}")
        }
        val shownEnd = end?.takeIf { it > 0 && !event.recurring && rule == null }
        return finish(event, request, event.id, start, shownEnd, allDay, rule, occurrenceEventId = null)
    }

    /** The `RRULE` the event, stored in [timeZone], gets. */
    private fun newRule(event: EventSnapshot, request: Request, start: Long, allDay: Boolean, timeZone: TimeZone): Result<String?> {
        fun refuse(message: String) = Result.failure<String?>(IllegalArgumentException(message))
        if (event.isException) return refuse("Event ${event.id} is one changed occurrence of a recurring event, so it can't repeat itself")
        if (event.recurring && event.rule == null) return refuse("Event ${event.id} repeats on a list of dates, which can't be changed")
        if (event.rule != null && request.repeat == null && request.interval == null && request.days == null) {
            return Recurrence.withEnd(event.rule, request.until, request.count, start, allDay)
        }
        return Recurrence.rule(
            repeat = request.repeat,
            interval = request.interval,
            days = request.days,
            until = request.until,
            count = request.count,
            startMillis = start,
            allDay = allDay,
            eventZone = timeZone,
            startDayHint = if (event.recurring) {
                "To move a recurring event to other days, end it with repeat_until and create a new one."
            } else {
                "Move the event to one of those days with start and end."
            },
        )
    }

    private fun updateOccurrence(event: EventSnapshot, occurrenceStart: String, request: Request): ToolResult {
        if (!event.recurring) {
            return ToolResult.error("Event ${event.id} is not recurring. Leave out occurrence_start to change it.")
        }
        if (request.changesRepeat) return ToolResult.error("One occurrence can't repeat: leave out occurrence_start to change how the whole event repeats")
        if (request.allDay != null && request.allDay != event.allDay) return ToolResult.error("all_day can't be changed for one occurrence")
        val wanted = CalendarUtils.parseEventTime(occurrenceStart, event.allDay)
            ?: return ToolResult.error("Invalid occurrence_start '$occurrenceStart'. Use the start from read_calendar, YYYY-MM-DD HH:mm")
        val occurrence = CalendarUtils.findOccurrence(context, event.id, wanted) ?: return ToolResult.error(
            "Event ${event.id} has no occurrence that starts at $occurrenceStart. Use the start from read_calendar; " +
                "an occurrence that was changed before has its own id there.",
        )
        val timeUpdate = CalendarUtils.resolveTimeUpdate(
            currentStart = occurrence.begin,
            currentEnd = occurrence.end,
            currentAllDay = event.allDay,
            start = request.start,
            end = request.end,
            allDay = null,
        )
        if (timeUpdate is TimeUpdate.Invalid) return ToolResult.error(timeUpdate.message)
        val changed = timeUpdate as? TimeUpdate.Changed

        val values = ContentValues().apply {
            request.putTexts(this)
            if (changed != null) {
                put(CalendarContract.Events.DTSTART, changed.startMillis)
                // The provider works out the end from the length, and refuses DTEND here.
                put(CalendarContract.Events.DURATION, Recurrence.duration(changed.startMillis, changed.endMillis, event.allDay))
            }
        }
        val occurrenceEventId = CalendarUtils.replaceOccurrence(context, event, occurrence.begin, values).getOrElse {
            return ToolResult.error("Failed to change the occurrence of event ${event.id} at $occurrenceStart: ${it.message}")
        }

        return finish(
            event, request, occurrenceEventId,
            start = changed?.startMillis ?: occurrence.begin,
            end = changed?.endMillis ?: occurrence.end,
            allDay = event.allDay,
            rule = null,
            occurrenceEventId = occurrenceEventId,
        )
    }

    /** Occurrences changed on their own that no longer belong for sure: past the new end, or from now on. */
    private fun leftBehind(event: EventSnapshot, request: Request): List<Map<String, Any?>> {
        val from = if (request.repeat == null && request.until != null) {
            Recurrence.untilEnd(request.until, event.allDay) ?: return emptyList()
        } else {
            System.currentTimeMillis()
        }
        return CalendarUtils.changedOccurrences(context, event.id, from)
    }

    /** Sets the reminder on the event with id [target], now that everything else is written, and reports the outcome. */
    private fun finish(
        event: EventSnapshot,
        request: Request,
        target: Long,
        start: Long,
        end: Long?,
        allDay: Boolean,
        rule: String?,
        occurrenceEventId: Long?,
    ): ToolResult {
        val reminderSet = request.reminder?.let { minutes ->
            CalendarUtils.replaceReminders(context, target, minutes.takeIf { it != NO_REMINDER })
        }
        // With other changes made, a refused reminder is reported, not an error that hides them.
        if (reminderSet == false && request.fields.size == 1 && occurrenceEventId == null) {
            return ToolResult.error("Failed to change the reminder of event ${event.id}")
        }
        return ToolResult.success(buildMap {
            put("event_id", event.id)
            put("updated_fields", if (reminderSet == false) request.fields - "reminder_minutes" else request.fields)
            put("title", request.title ?: event.title)
            put("start", CalendarUtils.formatTime(start, allDay))
            put("end", end?.let { CalendarUtils.formatTime(it, allDay) })
            put("all_day", allDay)
            occurrenceEventId?.let { put("occurrence_event_id", it) }
            rule?.let { put("recurrence_rule", it) }
            if (rule != null && event.recurring) put("changed_occurrences", leftBehind(event, request))
            reminderSet?.let { put("reminder_set", it) }
        })
    }

    private companion object {
        /** `reminder_minutes` for no reminder at all. */
        const val NO_REMINDER = -1

        /** The parameters that change something, in the order they are reported. */
        val FIELDS = listOf(
            "title", "description", "location", "start", "end", "all_day",
            "repeat", "repeat_interval", "repeat_days", "repeat_until", "repeat_count", "reminder_minutes",
        )
    }
}
