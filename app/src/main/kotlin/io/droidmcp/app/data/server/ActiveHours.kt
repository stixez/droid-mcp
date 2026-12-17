package io.droidmcp.app.data.server

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.format.TextStyle
import java.util.Locale

/**
 * When the server serves: from [start] to [end] (minutes after midnight) on [days] (1 = Monday …
 * 7 = Sunday). An [end] at or before [start] runs past midnight into the next day, and counts as
 * the day it started on. [start] equal to [end] means the whole day.
 */
data class ActiveHours(val start: Int, val end: Int, val days: Set<Int>) {

    /** Pure: whether the server serves at [at]. */
    fun allows(at: LocalDateTime): Boolean {
        val minute = at.hour * 60 + at.minute
        val day = at.dayOfWeek.value
        return when {
            start == end -> day in days
            start < end -> day in days && minute >= start && minute < end
            // Overnight: the evening part on a listed day, the morning part after one.
            else -> (day in days && minute >= start) || (previous(day) in days && minute < end)
        }
    }

    /**
     * Pure: the first moment after [after] at which [allows] changes, or null if it never does
     * (no days, or every day all day). Only [start], [end] and midnight (where "all day" changes
     * with the day) can change it, so those are the only candidates, over the next eight days.
     */
    fun nextChange(after: LocalDateTime): LocalDateTime? {
        val now = allows(after)
        val today = after.toLocalDate()
        return (0L..8L).asSequence()
            .flatMap { offset -> listOf(0, start, end).distinct().map { at(today.plusDays(offset), it) } }
            .filter { it.isAfter(after) }
            .sorted()
            .firstOrNull { allows(it) != now }
    }

    private fun at(date: LocalDate, minutes: Int) = LocalDateTime.of(date, LocalTime.of(minutes / 60, minutes % 60))

    private fun previous(day: Int) = if (day == 1) 7 else day - 1

    companion object {
        const val DEFAULT_START = 9 * 60
        const val DEFAULT_END = 18 * 60
        val WEEKDAYS: Set<Int> = (1..5).toSet()
    }
}

/** Pure: "18:00" (or "6:00 PM") when [at] is on [now]'s day, else with the short weekday: "Mon 09:00". */
fun formatWhen(at: LocalDateTime, now: LocalDateTime, locale: Locale = Locale.getDefault()): String {
    val time = at.toLocalTime().format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))
    if (at.toLocalDate() == now.toLocalDate()) return time
    return "${at.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)} $time"
}

/** Pure: minutes after midnight as a clock time in [locale]'s style. */
fun formatMinutes(minutes: Int, locale: Locale = Locale.getDefault()): String =
    LocalTime.of(minutes / 60 % 24, minutes % 60).format(DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale))

/** Monday first, as the day chips show them. */
val WEEK: List<DayOfWeek> = DayOfWeek.entries
