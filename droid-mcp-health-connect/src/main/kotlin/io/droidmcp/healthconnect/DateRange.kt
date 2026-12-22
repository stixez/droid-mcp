package io.droidmcp.healthconnect

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** Whole days from [start] to [end], both included. */
internal data class DateRange(val start: LocalDate, val end: LocalDate) {

    val days: Long get() = ChronoUnit.DAYS.between(start, end) + 1

    /**
     * The first day whose data is sure to be there when the user hasn't allowed older data
     * ([historyAllowed]), or null when the whole range is. Health Connect then silently leaves out
     * what is more than 30 days older than the first grant; that date isn't known here, so days
     * before the result may or may not be complete.
     */
    fun incompleteBefore(historyAllowed: Boolean, today: LocalDate = LocalDate.now()): LocalDate? =
        today.minusDays(HISTORY_DAYS).takeIf { !historyAllowed && start.isBefore(it) }

    companion object {
        private const val HISTORY_DAYS = 29L

        /**
         * The range in a tool's `start_date` and `end_date`. Without an end it ends today; without a
         * start it covers the [defaultDays] days up to the end.
         *
         * @return the range, or a failure whose message is the tool error.
         */
        fun parse(params: Map<String, Any>, defaultDays: Long, maxDays: Long, today: LocalDate = LocalDate.now()): Result<DateRange> =
            runCatching {
                val end = date(params, "end_date") ?: today
                val start = date(params, "start_date") ?: end.minusDays(defaultDays - 1)
                require(!start.isAfter(end)) { "start_date must not be after end_date" }
                DateRange(start, end).also { require(it.days <= maxDays) { "The range can cover at most $maxDays days" } }
            }

        private fun date(params: Map<String, Any>, name: String): LocalDate? {
            val text = params[name]?.toString()?.trim() ?: return null
            return try {
                LocalDate.parse(text)
            } catch (_: DateTimeParseException) {
                throw IllegalArgumentException("$name must be a date in YYYY-MM-DD format")
            }
        }
    }
}

/** Whether something that ended at [end] did so on a day of [range], in the zone it was recorded in. */
internal fun endsIn(range: DateRange, end: Instant, offset: ZoneOffset?): Boolean {
    val day = end.atZone(offset ?: ZoneId.systemDefault()).toLocalDate()
    return !day.isBefore(range.start) && !day.isAfter(range.end)
}
