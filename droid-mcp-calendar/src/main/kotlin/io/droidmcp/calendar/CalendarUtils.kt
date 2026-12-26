package io.droidmcp.calendar

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.CalendarContract
import io.droidmcp.core.support.StrictDates
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Snapshot of one (non-deleted) `CalendarContract.Events` row, as needed by [UpdateEventTool]
 * and [DeleteEventTool]. [dtEnd] is null when the provider stores a `DURATION` instead (recurring
 * events); [recurring] is true when the row carries an `RRULE` ([rule]) or `RDATE`. [isException] is
 * true for an occurrence of a series that was changed on its own. [isSynced] is true once the event has
 * an id on its account's server; one in a calendar only on the phone never does.
 */
internal data class EventSnapshot(
    val id: Long,
    val title: String?,
    val dtStart: Long,
    val dtEnd: Long?,
    val allDay: Boolean,
    val recurring: Boolean,
    val accessLevel: Int,
    val rule: String?,
    val timeZone: TimeZone,
    val isException: Boolean,
    val isSynced: Boolean,
)

/** One time a recurring event happens: exact epoch millis. */
internal class Occurrence(val begin: Long, val end: Long)

/** Outcome of [CalendarUtils.resolveTimeUpdate] for a partial start/end/all_day update. */
internal sealed interface TimeUpdate {
    /** No time field changes; only non-time columns are written. */
    data object Unchanged : TimeUpdate

    /** The event's new `DTSTART`/`DTEND` (epoch millis) and `ALL_DAY` flag, already validated. */
    data class Changed(val startMillis: Long, val endMillis: Long, val allDay: Boolean) : TimeUpdate

    /** The requested change is invalid; [message] is returned to the caller as the tool error. */
    data class Invalid(val message: String) : TimeUpdate
}

/** Shared helpers for the calendar tools: event-time parsing, formatting and event lookup. */
internal object CalendarUtils {

    private const val DAY_MILLIS = 86_400_000L
    private const val MINUTE_MILLIS = 60_000L

    /** What calendar apps offer at most: 4 weeks. */
    const val MAX_REMINDER_MINUTES = 40_320

    /** UTC — the timezone `CalendarContract` stores all-day events in (midnight UTC boundaries). */
    val UTC: TimeZone = TimeZone.getTimeZone("UTC")

    /** Formats epoch [millis] as `yyyy-MM-dd HH:mm` — in UTC for all-day events, device zone otherwise. */
    fun formatTime(millis: Long, allDay: Boolean): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = if (allDay) UTC else TimeZone.getDefault()
        }.format(Date(millis))

    /**
     * Parses an event boundary. Timed events ([allDay] false) take `yyyy-MM-dd HH:mm` in
     * [timeZone]. All-day events take `yyyy-MM-dd` (or `yyyy-MM-dd 00:00`, the shape
     * `read_calendar` prints) at UTC midnight, the form `CalendarContract` stores them in; any
     * other time of day is rejected. Strict: null on any mismatch.
     */
    fun parseEventTime(input: String, allDay: Boolean, timeZone: TimeZone = TimeZone.getDefault()): Long? {
        if (!allDay) return StrictDates.parse("yyyy-MM-dd HH:mm", input, timeZone)?.time
        StrictDates.parse("yyyy-MM-dd", input, UTC)?.let { return it.time }
        return StrictDates.parse("yyyy-MM-dd HH:mm", input, UTC)?.time?.takeIf { it % DAY_MILLIS == 0L }
    }

    /**
     * Works out the new times for a partial event update. [start]/[end]/[allDay] are the caller's
     * optional inputs; the `current*` values are the stored event's. A side that is not supplied
     * keeps its stored value, and `end > start` is checked against the *effective* pair, so moving
     * only the start past the stored end is rejected. Changing [allDay] needs both [start] and
     * [end], since a timed instant and a UTC-midnight date don't convert into each other.
     */
    fun resolveTimeUpdate(
        currentStart: Long,
        currentEnd: Long?,
        currentAllDay: Boolean,
        start: String?,
        end: String?,
        allDay: Boolean?,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): TimeUpdate {
        if (start == null && end == null && (allDay == null || allDay == currentAllDay)) return TimeUpdate.Unchanged
        val targetAllDay = allDay ?: currentAllDay
        if (targetAllDay != currentAllDay && (start == null || end == null)) {
            return TimeUpdate.Invalid("Changing all_day requires both start and end")
        }
        val format = if (targetAllDay) "YYYY-MM-DD (all-day)" else "YYYY-MM-DD HH:mm"
        val newStart = if (start != null) {
            parseEventTime(start, targetAllDay, timeZone)
                ?: return TimeUpdate.Invalid("Invalid start '$start'. Use format: $format")
        } else {
            currentStart
        }
        val newEnd = if (end != null) {
            parseEventTime(end, targetAllDay, timeZone)
                ?: return TimeUpdate.Invalid("Invalid end '$end'. Use format: $format")
        } else {
            currentEnd ?: return TimeUpdate.Invalid("The event has no stored end time; provide end as well")
        }
        if (newEnd <= newStart) {
            return TimeUpdate.Invalid(
                when {
                    start == null -> "end must be after the event's existing start"
                    end == null -> "start must be before the event's existing end"
                    else -> "end must be after start"
                },
            )
        }
        return TimeUpdate.Changed(newStart, newEnd, targetAllDay)
    }

    /**
     * Looks up event [eventId] in `CalendarContract.Events`, skipping rows already marked
     * `DELETED` (a sync adapter hasn't purged them yet). The row carries its calendar's
     * `CALENDAR_ACCESS_LEVEL`, so callers can refuse read-only calendars. Null if not found, or if it
     * is an occurrence that was deleted on its own: its row stays, cancelled.
     */
    fun findEvent(context: Context, eventId: Long): EventSnapshot? {
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.TITLE,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.ALL_DAY,
            CalendarContract.Events.RRULE,
            CalendarContract.Events.RDATE,
            CalendarContract.Events.CALENDAR_ACCESS_LEVEL,
            CalendarContract.Events.EVENT_TIMEZONE,
            CalendarContract.Events.ORIGINAL_ID,
            CalendarContract.Events.STATUS,
            CalendarContract.Events._SYNC_ID,
        )
        val selection = "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DELETED} != 1"
        return context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI, projection, selection, arrayOf(eventId.toString()), null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val isException = !cursor.getString(9).isNullOrEmpty()
            if (isException && !cursor.isNull(10) && cursor.getInt(10) == CalendarContract.Events.STATUS_CANCELED) return@use null
            EventSnapshot(
                id = cursor.getLong(0),
                title = cursor.getString(1),
                dtStart = cursor.getLong(2),
                dtEnd = if (cursor.isNull(3)) null else cursor.getLong(3),
                allDay = cursor.getInt(4) == 1,
                recurring = !cursor.getString(5).isNullOrEmpty() || !cursor.getString(6).isNullOrEmpty(),
                accessLevel = cursor.getInt(7),
                rule = cursor.getString(5)?.ifEmpty { null },
                timeZone = cursor.getString(8)?.ifEmpty { null }?.let(TimeZone::getTimeZone) ?: TimeZone.getDefault(),
                isException = isException,
                isSynced = !cursor.getString(11).isNullOrEmpty(),
            )
        }
    }

    /** The occurrence of [eventId] that begins in the minute that starts at [minuteStart], or null. */
    fun findOccurrence(context: Context, eventId: Long, minuteStart: Long): Occurrence? {
        val minute = minuteStart - Math.floorMod(minuteStart, MINUTE_MILLIS)
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, minute)
            ContentUris.appendId(it, minute + MINUTE_MILLIS)
        }.build()
        context.contentResolver.query(
            uri,
            arrayOf(CalendarContract.Instances.EVENT_ID, CalendarContract.Instances.BEGIN, CalendarContract.Instances.END),
            null, null, null,
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                val begin = cursor.getLong(1)
                if (cursor.getLong(0) == eventId && begin in minute until minute + MINUTE_MILLIS) return Occurrence(begin, cursor.getLong(2))
            }
        }
        return null
    }

    /**
     * Replaces the occurrence of [event] at [begin] with an event of its own that has [values], or
     * with nothing when they cancel it. Returns the new event's id; fails when the calendar refuses.
     *
     * The provider matches such an event to its series by the id the series has on its server. Without
     * one (a calendar only on the phone, or an event not synced yet) the insert works, but the whole
     * series drops out of the calendar until the provider next works out its occurrences, and then the
     * original one is back too. Looking afterwards doesn't show that, so such a series is refused first.
     */
    fun replaceOccurrence(context: Context, event: EventSnapshot, begin: Long, values: ContentValues): Result<Long> = runCatching {
        if (!event.isSynced) {
            error(
                "Android can't change a single occurrence of an event that isn't synced to an account. " +
                    "If its calendar is synced, try again after the next sync",
            )
        }
        values.put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, begin)
        val series = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, event.id)
        // The provider reports some refusals only in its log.
        val id = context.contentResolver.insert(series, values)?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 }
            ?: error("the calendar refused it")
        if (findOccurrence(context, event.id, begin) != null) {
            context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, id), null, null)
            error("the original occurrence stayed in the calendar")
        }
        id
    }

    /**
     * Occurrences of [eventId] that were changed on their own and are still in the calendar, from those
     * that originally began at [from] on. They are events of their own, so changing how the series
     * repeats leaves them where they are.
     */
    fun changedOccurrences(context: Context, eventId: Long, from: Long): List<Map<String, Any?>> {
        val found = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events._ID,
                CalendarContract.Events.TITLE,
                CalendarContract.Events.DTSTART,
                CalendarContract.Events.ALL_DAY,
                CalendarContract.Events.STATUS,
                CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
            ),
            "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.DELETED} != 1",
            arrayOf(eventId.toString()),
            "${CalendarContract.Events.DTSTART} ASC",
        )?.use { cursor ->
            while (cursor.moveToNext()) {
                if (!cursor.isNull(4) && cursor.getInt(4) == CalendarContract.Events.STATUS_CANCELED) continue
                if (cursor.getLong(5) < from) continue
                found += mapOf(
                    "event_id" to cursor.getLong(0),
                    "title" to cursor.getString(1),
                    "start" to formatTime(cursor.getLong(2), cursor.getInt(3) == 1),
                )
            }
        }
        return found
    }

    /** Adds an alert [minutes] before event [eventId]; false when the calendar doesn't take it. */
    fun addReminder(context: Context, eventId: Long, minutes: Int): Boolean = try {
        val values = ContentValues().apply {
            put(CalendarContract.Reminders.EVENT_ID, eventId)
            put(CalendarContract.Reminders.MINUTES, minutes)
            put(CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT)
        }
        context.contentResolver.insert(CalendarContract.Reminders.CONTENT_URI, values) != null
    } catch (_: Exception) {
        false
    }

    /**
     * Leaves event [eventId] with one alert, [minutes] before it, or with none when [minutes] is null.
     * The new one goes in before the others go, so a calendar that refuses it keeps what it had.
     */
    fun replaceReminders(context: Context, eventId: Long, minutes: Int?): Boolean = try {
        val old = mutableListOf<Long>()
        context.contentResolver.query(
            CalendarContract.Reminders.CONTENT_URI,
            arrayOf(CalendarContract.Reminders._ID),
            "${CalendarContract.Reminders.EVENT_ID} = ?",
            arrayOf(eventId.toString()),
            null,
        )?.use { cursor -> while (cursor.moveToNext()) old += cursor.getLong(0) }
        if (minutes == null || addReminder(context, eventId, minutes)) {
            old.forEach { context.contentResolver.delete(ContentUris.withAppendedId(CalendarContract.Reminders.CONTENT_URI, it), null, null) }
            true
        } else {
            false
        }
    } catch (_: Exception) {
        false
    }

    /** The whole number [name], null when absent; fails rather than ignoring something else. */
    fun intParam(params: Map<String, Any>, name: String): Result<Int?> {
        val value = params[name] ?: return Result.success(null)
        val number = (value as? Number)?.toInt() ?: value.toString().trim().toIntOrNull()
        return if (number == null) Result.failure(IllegalArgumentException("$name must be a whole number")) else Result.success(number)
    }

    /** The `CALENDAR_ACCESS_LEVEL` of calendar [calendarId], or null if there is no such calendar. */
    fun calendarAccessLevel(context: Context, calendarId: Long): Int? = context.contentResolver.query(
        CalendarContract.Calendars.CONTENT_URI,
        arrayOf(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL),
        "${CalendarContract.Calendars._ID} = ?",
        arrayOf(calendarId.toString()),
        null,
    )?.use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else null }

    /** A calendar's ARGB color as `#RRGGBB` (alpha dropped). */
    fun formatColor(argb: Int): String = String.format(Locale.US, "#%06X", argb and 0xFFFFFF)

    /** Reads an id param given as a number or numeric string; null if absent, non-numeric or not positive. */
    fun parseId(value: Any?): Long? =
        ((value as? Number)?.toLong() ?: value?.toString()?.trim()?.toLongOrNull())?.takeIf { it > 0 }
}
