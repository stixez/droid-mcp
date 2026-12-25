package io.droidmcp.calendar

import io.droidmcp.core.support.StrictDates
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** How `create_event` and `update_event` repeat an event: their `repeat*` parameters, turned into an iCalendar `RRULE`. */
internal object Recurrence {

    /** Accepted `repeat` values, mapped to `FREQ`. */
    val FREQUENCIES: Map<String, String> = linkedMapOf(
        "daily" to "DAILY",
        "weekly" to "WEEKLY",
        "monthly" to "MONTHLY",
        "yearly" to "YEARLY",
    )

    const val MAX_INTERVAL = 99
    const val MAX_COUNT = 999

    private class Day(val short: String, val full: String, val rrule: String, val calendarDay: Int)

    private val DAYS = listOf(
        Day("mon", "monday", "MO", Calendar.MONDAY),
        Day("tue", "tuesday", "TU", Calendar.TUESDAY),
        Day("wed", "wednesday", "WE", Calendar.WEDNESDAY),
        Day("thu", "thursday", "TH", Calendar.THURSDAY),
        Day("fri", "friday", "FR", Calendar.FRIDAY),
        Day("sat", "saturday", "SA", Calendar.SATURDAY),
        Day("sun", "sunday", "SU", Calendar.SUNDAY),
    )

    /**
     * Pure: the `RRULE` for an event that starts at [startMillis], or null when nothing repeats. Fails,
     * with a message for the caller, on values that contradict each other or would silently repeat
     * differently than asked: days without `weekly`, an end before the start, or [days] that leave out
     * the day the event starts on; [startDayHint] then says what to do instead.
     *
     * [days] and [until] are meant in [timeZone], the phone's. An event saved in another zone
     * ([eventZone]) repeats by its own weekdays, so the days are moved to those.
     */
    fun rule(
        repeat: String?,
        interval: Int?,
        days: String?,
        until: String?,
        count: Int?,
        startMillis: Long,
        allDay: Boolean,
        timeZone: TimeZone = TimeZone.getDefault(),
        eventZone: TimeZone = timeZone,
        startDayHint: String = "Start on the first day it should happen.",
    ): Result<String?> {
        if (repeat == null) {
            val extra = listOfNotNull(
                interval?.let { "repeat_interval" },
                days?.let { "repeat_days" },
                until?.let { "repeat_until" },
                count?.let { "repeat_count" },
            )
            return if (extra.isEmpty()) Result.success(null) else fail("${extra.first()} needs repeat")
        }
        val frequency = FREQUENCIES[repeat.trim().lowercase()]
            ?: return fail("repeat must be one of: ${FREQUENCIES.keys.joinToString()}")
        if (interval != null && interval !in 1..MAX_INTERVAL) return fail("repeat_interval must be 1-$MAX_INTERVAL")
        val zone = if (allDay) CalendarUtils.UTC else timeZone
        val parts = mutableListOf("FREQ=$frequency")
        endPart(until, count, startMillis, allDay, zone).getOrElse { return Result.failure(it) }?.let { parts += it }
        interval?.takeIf { it > 1 }?.let { parts += "INTERVAL=$it" }
        if (days != null) {
            if (frequency != "WEEKLY") return fail("repeat_days needs repeat weekly")
            val picked = parseDays(days).getOrElse { return Result.failure(it) }
            val startDay = weekday(startMillis, zone)
            if (picked.none { it.calendarDay == startDay }) {
                val name = DAYS.first { it.calendarDay == startDay }.full.replaceFirstChar { it.uppercase() }
                return fail("start is a $name, which is not in repeat_days. $startDayHint")
            }
            // 0, or a day either way: Wednesday 02:00 in Zagreb is Tuesday 20:00 in New York.
            val shift = if (allDay) 0 else weekday(startMillis, eventZone) - startDay
            val stored = picked.map { DAYS[Math.floorMod(DAYS.indexOf(it) + shift, DAYS.size)] }
            parts += "BYDAY=" + DAYS.filter { it in stored }.joinToString(",") { it.rrule }
        }
        return Result.success(parts.joinToString(";"))
    }

    /**
     * Pure: the stored [rule] of an event that starts at [startMillis], ending at [until] or after [count]
     * times instead of whenever it ended before. [timeZone] is the phone's. Fails like [rule].
     */
    fun withEnd(
        rule: String,
        until: String?,
        count: Int?,
        startMillis: Long,
        allDay: Boolean,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): Result<String> {
        // The provider allows several rules, a line each. No calendar app makes them.
        if (rule.trim().contains('\n')) return fail("The event has several repeat rules, which can't be changed")
        val end = endPart(until, count, startMillis, allDay, if (allDay) CalendarUtils.UTC else timeZone).getOrElse { return Result.failure(it) }
        val kept = rule.trim().split(";").filterNot { it.isEmpty() || it.startsWith("UNTIL=", ignoreCase = true) || it.startsWith("COUNT=", ignoreCase = true) }
        return Result.success((kept + listOfNotNull(end)).joinToString(";"))
    }

    /** The part of a rule that says when it ends; null when it doesn't. */
    private fun endPart(until: String?, count: Int?, startMillis: Long, allDay: Boolean, zone: TimeZone): Result<String?> {
        if (count != null && count !in 1..MAX_COUNT) return fail("repeat_count must be 1-$MAX_COUNT")
        if (until != null && count != null) return fail("Pass repeat_until or repeat_count, not both")
        if (until != null) return untilValue(until, startMillis, allDay, zone).map { "UNTIL=$it" }
        return Result.success(count?.let { "COUNT=$it" })
    }

    /** The event's length as the provider wants it for a recurring event: whole days or seconds. */
    fun duration(startMillis: Long, endMillis: Long, allDay: Boolean): String =
        if (allDay) "P${(endMillis - startMillis) / DAY_MILLIS}D" else "P${(endMillis - startMillis) / 1000}S"

    /** `UNTIL` for the last day [until]: a date for all-day events, else the end of that day in UTC, as RFC 5545 asks. */
    private fun untilValue(until: String, startMillis: Long, allDay: Boolean, zone: TimeZone): Result<String> {
        val end = untilEnd(until, zone) ?: return fail("Invalid repeat_until '$until'. Use format: YYYY-MM-DD")
        if (end <= startMillis) return fail("repeat_until must not be before start")
        // For all-day events the last second, in UTC, is on the day itself.
        val format = SimpleDateFormat(if (allDay) "yyyyMMdd" else "yyyyMMdd'T'HHmmss'Z'", Locale.US).apply { timeZone = CalendarUtils.UTC }
        return Result.success(format.format(Date(end - 1000)))
    }

    /** When the day [until] is over for the user, or null when it isn't a date. */
    fun untilEnd(until: String, allDay: Boolean, timeZone: TimeZone = TimeZone.getDefault()): Long? =
        untilEnd(until, if (allDay) CalendarUtils.UTC else timeZone)

    private fun untilEnd(until: String, zone: TimeZone): Long? {
        val day = StrictDates.parse("yyyy-MM-dd", until, zone) ?: return null
        return Calendar.getInstance(zone).apply {
            time = day
            add(Calendar.DAY_OF_MONTH, 1) // not + 24 h: a day can have 23 or 25
        }.timeInMillis
    }

    private fun weekday(millis: Long, zone: TimeZone): Int = Calendar.getInstance(zone).apply { timeInMillis = millis }.get(Calendar.DAY_OF_WEEK)

    private fun parseDays(value: String): Result<List<Day>> {
        val names = value.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return fail("repeat_days must name at least one day, e.g. mon,wed")
        val days = names.map { name ->
            DAYS.firstOrNull { it.short == name || it.full == name }
                ?: return fail("Unknown day '$name' in repeat_days. Use mon, tue, wed, thu, fri, sat, sun")
        }
        return Result.success(DAYS.filter { it in days })
    }

    private fun <T> fail(message: String): Result<T> = Result.failure(IllegalArgumentException(message))

    private const val DAY_MILLIS = 86_400_000L
}
