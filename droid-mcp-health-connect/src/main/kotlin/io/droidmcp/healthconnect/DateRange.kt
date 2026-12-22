package io.droidmcp.healthconnect

import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** Whole days from [start] to [end], both included. */
internal data class DateRange(val start: LocalDate, val end: LocalDate) {

    val days: Long get() = ChronoUnit.DAYS.between(start, end) + 1

    companion object {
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
