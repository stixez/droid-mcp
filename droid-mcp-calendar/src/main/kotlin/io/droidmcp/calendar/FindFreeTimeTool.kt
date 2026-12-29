package io.droidmcp.calendar

import android.content.ContentUris
import android.content.Context
import android.provider.CalendarContract
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.time.temporal.ChronoUnit

/**
 * Finds the gaps between timed events in the calendars shown in the calendar app, within the same
 * hours of each day. Events marked as free, cancelled or declined don't count. All-day events don't
 * take up time either, as most are birthdays and holidays; they are returned next to the gaps, so
 * the reader can tell a day off from a birthday. Requires `READ_CALENDAR`.
 *
 * Output: `slots` (list of {start, end, minutes}, times `yyyy-MM-dd HH:mm`), `count`, `more` and
 * `all_day_events` (list of {title, start_date, end_date}, left out for a client without `read_calendar`).
 */
class FindFreeTimeTool internal constructor(
    private val now: () -> ZonedDateTime,
    private val read: (from: Instant, to: Instant) -> List<CalendarBlock>?,
) : McpTool {

    constructor(context: Context) : this({ ZonedDateTime.now() }, { from, to -> readOccurrences(context, from, to) })

    override val name = "find_free_time"
    override val description = "Find free time in the calendar: gaps of at least duration_minutes within the given hours of each day. Returns each gap's start, end and length, plus all-day events, which don't count as busy. To see the events themselves, use read_calendar."
    override val parameters = listOf(
        ToolParameter("start_date", "First day in YYYY-MM-DD format. Default today. Past time is left out.", ParameterType.STRING),
        ToolParameter("end_date", "Last day in YYYY-MM-DD format, at most $MAX_DAYS days in all. Default start_date.", ParameterType.STRING),
        ToolParameter("duration_minutes", "Shortest gap that counts. Default 30.", ParameterType.INTEGER, minimum = 5.0, maximum = 1440.0),
        ToolParameter("day_start", "Earliest time of day, HH:mm. Default 09:00.", ParameterType.STRING),
        ToolParameter("day_end", "Latest time of day, HH:mm, or 24:00 for midnight. Default 17:00.", ParameterType.STRING),
        ToolParameter("skip_weekends", "Leave out Saturdays and Sundays. Default false.", ParameterType.BOOLEAN),
        ToolParameter("limit", "Max number of gaps to return. Default 20.", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("slots") {
            string("start")
            string("end")
            integer("minutes")
        }
        integer("count")
        boolean("more", "There are further gaps than limit allows")
        array("all_day_events", optional = true) {
            string("title", nullable = true)
            string("start_date")
            string("end_date", "Last day of the event")
        }
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val now = now()
        val zone = now.zone
        val first = date(params["start_date"], now.toLocalDate()) ?: return badDate("start_date", params)
        val last = date(params["end_date"], first) ?: return badDate("end_date", params)
        if (last < first) return ToolResult.error("end_date must not be before start_date")
        if (ChronoUnit.DAYS.between(first, last) >= MAX_DAYS) return ToolResult.error("At most $MAX_DAYS days at a time")
        val from = minuteOfDay(params["day_start"], 9 * 60) ?: return badTime("day_start", params)
        val to = minuteOfDay(params["day_end"], 17 * 60) ?: return badTime("day_end", params)
        if (to <= from) return ToolResult.error("day_end must be after day_start")
        val minutes = (params["duration_minutes"] as? Number)?.toInt()?.coerceIn(5, 1440) ?: 30
        val skipWeekends = params["skip_weekends"] as? Boolean ?: false
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 20

        val windows = generateSequence(first) { it.plusDays(1) }.takeWhile { it <= last }
            .filterNot { skipWeekends && (it.dayOfWeek == DayOfWeek.SATURDAY || it.dayOfWeek == DayOfWeek.SUNDAY) }
            .map { day -> Span(instant(day, from, zone), instant(day, to, zone)) }
            .mapNotNull { it.after(now.toInstant().roundUpToMinute()) }
            .toList()
        val (busy, allDay) = readEvents(first, last, zone) ?: return ToolResult.error("Couldn't read the calendar")
        val slots = freeSpans(windows, busy, minutes)
        return ToolResult.success(buildMap {
            put("slots", slots.take(limit).map {
                mapOf("start" to format(it.start, zone), "end" to format(it.end, zone), "minutes" to it.minutes)
            })
            put("count", minOf(slots.size, limit))
            put("more", slots.size > limit)
            if (canCallTool("read_calendar")) put("all_day_events", allDay)
        })
    }

    /** Busy times and all-day events that touch [first] to [last]; null when there's no answer. */
    private fun readEvents(first: LocalDate, last: LocalDate, zone: ZoneId): Pair<List<Span>, List<Map<String, Any?>>>? {
        val from = first.minusDays(1).atStartOfDay(zone).toInstant()
        val to = last.plusDays(2).atStartOfDay(zone).toInstant()
        val busy = mutableListOf<Span>()
        val allDay = mutableListOf<Map<String, Any?>>()
        for (event in read(from, to) ?: return null) {
            if (event.status == CalendarContract.Events.STATUS_CANCELED) continue
            if (event.selfStatus == CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED) continue
            if (event.allDay) {
                // Stored from midnight to midnight in UTC, with the end exclusive.
                val startDay = event.begin.atZone(ZoneOffset.UTC).toLocalDate()
                val endDay = event.end.minusMillis(1).atZone(ZoneOffset.UTC).toLocalDate().coerceAtLeast(startDay)
                if (startDay <= last && endDay >= first) {
                    allDay += mapOf("title" to event.title, "start_date" to startDay.toString(), "end_date" to endDay.toString())
                }
            } else if (event.availability != CalendarContract.Events.AVAILABILITY_FREE) {
                busy += Span(event.begin, event.end)
            }
        }
        return busy to allDay
    }

    private fun date(value: Any?, default: LocalDate): LocalDate? = when (val text = value?.toString()?.trim()) {
        null -> default
        else -> try {
            LocalDate.parse(text, DATE)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    private fun badDate(name: String, params: Map<String, Any>) = ToolResult.error("Invalid $name '${params[name]}'. Use format: YYYY-MM-DD")

    private fun badTime(name: String, params: Map<String, Any>) = ToolResult.error("Invalid $name '${params[name]}'. Use format: HH:mm")

    private companion object {
        const val MAX_DAYS = 31
        val DATE: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
        val DATE_TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm")

        fun format(instant: Instant, zone: ZoneId): String = DATE_TIME.format(LocalDateTime.ofInstant(instant, zone))
    }
}

/** One occurrence of an event, with the columns that say whether it takes up time. */
internal class CalendarBlock(
    val title: String?,
    val begin: Instant,
    val end: Instant,
    val allDay: Boolean = false,
    val availability: Int = CalendarContract.Events.AVAILABILITY_BUSY,
    val status: Int? = null,
    val selfStatus: Int = 0,
)

/** Everything between [from] and [to] in the calendars the user shows; null when the calendar doesn't answer. */
private fun readOccurrences(context: Context, from: Instant, to: Instant): List<CalendarBlock>? {
    val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
        ContentUris.appendId(it, from.toEpochMilli())
        ContentUris.appendId(it, to.toEpochMilli())
    }.build()
    val projection = arrayOf(
        CalendarContract.Instances.TITLE,
        CalendarContract.Instances.BEGIN,
        CalendarContract.Instances.END,
        CalendarContract.Instances.ALL_DAY,
        CalendarContract.Instances.AVAILABILITY,
        CalendarContract.Instances.STATUS,
        CalendarContract.Instances.SELF_ATTENDEE_STATUS,
    )
    return context.contentResolver.query(
        uri, projection, "${CalendarContract.Instances.VISIBLE} = 1", null, "${CalendarContract.Instances.BEGIN} ASC",
    )?.use {
        buildList {
            while (it.moveToNext()) {
                add(
                    CalendarBlock(
                        title = it.getString(0),
                        begin = Instant.ofEpochMilli(it.getLong(1)),
                        end = Instant.ofEpochMilli(it.getLong(2)),
                        allDay = it.getInt(3) == 1,
                        availability = it.getInt(4),
                        status = if (it.isNull(5)) null else it.getInt(5),
                        selfStatus = it.getInt(6),
                    ),
                )
            }
        }
    }
}

/** A stretch of time, [end] exclusive. */
internal data class Span(val start: Instant, val end: Instant) {
    val minutes: Long get() = ChronoUnit.MINUTES.between(start, end)

    /** The part from [moment] on, or null when nothing is left. */
    fun after(moment: Instant): Span? = copy(start = maxOf(start, moment)).takeIf { it.start < it.end }
}

/** Minutes since midnight of an `HH:mm` [value] (24:00 included), [default] when absent, null when it isn't one. */
internal fun minuteOfDay(value: Any?, default: Int): Int? {
    val text = value?.toString()?.trim() ?: return default
    if (text == "24:00") return 24 * 60
    val match = Regex("([01]?\\d|2[0-3]):([0-5]\\d)").matchEntire(text) ?: return null
    return match.groupValues[1].toInt() * 60 + match.groupValues[2].toInt()
}

/** The wall-clock time [minute] of [day], which a clock change can move, not that many minutes after midnight. */
internal fun instant(day: LocalDate, minute: Int, zone: ZoneId): Instant =
    if (minute == 24 * 60) day.plusDays(1).atStartOfDay(zone).toInstant()
    else day.atTime(LocalTime.ofSecondOfDay(minute * 60L)).atZone(zone).toInstant()

internal fun Instant.roundUpToMinute(): Instant =
    truncatedTo(ChronoUnit.MINUTES).let { if (it == this) it else it.plusSeconds(60) }

/** What is left of [windows] outside [busy], in stretches of at least [minutes]. Both can overlap and come in any order. */
internal fun freeSpans(windows: List<Span>, busy: List<Span>, minutes: Int): List<Span> {
    val sorted = busy.filter { it.start < it.end }.sortedBy { it.start }
    return windows.sortedBy { it.start }.flatMap { window ->
        buildList {
            var free = window.start
            for (event in sorted) {
                if (event.end <= free) continue
                if (event.start >= window.end) break
                if (event.start > free) add(Span(free, event.start))
                free = event.end
            }
            if (free < window.end) add(Span(free, window.end))
        }
    }.filter { it.minutes >= minutes }
}
