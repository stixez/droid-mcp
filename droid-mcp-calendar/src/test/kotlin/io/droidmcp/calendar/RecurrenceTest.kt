package io.droidmcp.calendar

import com.google.common.truth.Truth.assertThat
import java.util.TimeZone
import org.junit.jupiter.api.Test

class RecurrenceTest {

    private val zagreb = TimeZone.getTimeZone("Europe/Zagreb")

    /** 2026-05-05 is a Tuesday. */
    private fun rule(
        repeat: String? = "weekly",
        interval: Int? = null,
        days: String? = null,
        until: String? = null,
        count: Int? = null,
        start: String = "2026-05-05 18:00",
        allDay: Boolean = false,
    ) = Recurrence.rule(repeat, interval, days, until, count, CalendarUtils.parseEventTime(start, allDay, zagreb)!!, allDay, zagreb)

    private fun error(result: Result<String?>) = result.exceptionOrNull()?.message

    @Test
    fun `nothing repeats without repeat`() {
        assertThat(rule(repeat = null).getOrThrow()).isNull()
        assertThat(error(rule(repeat = null, count = 3))).isEqualTo("repeat_count needs repeat")
        assertThat(error(rule(repeat = null, days = "mon"))).isEqualTo("repeat_days needs repeat")
    }

    @Test
    fun `builds the rule`() {
        assertThat(rule().getOrThrow()).isEqualTo("FREQ=WEEKLY")
        assertThat(rule(repeat = "Daily", interval = 1).getOrThrow()).isEqualTo("FREQ=DAILY")
        assertThat(rule(repeat = "yearly", interval = 4, count = 5).getOrThrow()).isEqualTo("FREQ=YEARLY;COUNT=5;INTERVAL=4")
        assertThat(rule(interval = 2, days = "Thursday, tue,tue").getOrThrow()).isEqualTo("FREQ=WEEKLY;INTERVAL=2;BYDAY=TU,TH")
    }

    @Test
    fun `a stored rule gets another end and keeps the rest`() {
        fun withEnd(rule: String, until: String? = null, count: Int? = null) =
            Recurrence.withEnd(rule, until, count, CalendarUtils.parseEventTime("2026-05-05 18:00", false, zagreb)!!, false, zagreb)
        assertThat(withEnd("FREQ=WEEKLY;WKST=MO;BYDAY=TU,TH", until = "2026-06-30").getOrThrow())
            .isEqualTo("FREQ=WEEKLY;WKST=MO;BYDAY=TU,TH;UNTIL=20260630T215959Z")
        assertThat(withEnd("FREQ=WEEKLY;UNTIL=20261231T225959Z;BYDAY=TU", count = 4).getOrThrow()).isEqualTo("FREQ=WEEKLY;BYDAY=TU;COUNT=4")
        assertThat(withEnd("FREQ=DAILY;COUNT=10;", until = "2026-05-05").getOrThrow()).isEqualTo("FREQ=DAILY;UNTIL=20260505T215959Z")
        assertThat(withEnd("FREQ=DAILY", until = "2026-05-04").exceptionOrNull()?.message).isEqualTo("repeat_until must not be before start")
        assertThat(withEnd("FREQ=DAILY", until = "2026-06-01", count = 3).exceptionOrNull()?.message).contains("not both")
        assertThat(withEnd("FREQ=DAILY\nFREQ=WEEKLY", count = 3).isFailure).isTrue()
    }

    @Test
    fun `until covers the whole last day`() {
        // The end of 30 June in Zagreb (UTC+2), and of 31 December (UTC+1).
        assertThat(rule(until = "2026-06-30").getOrThrow()).isEqualTo("FREQ=WEEKLY;UNTIL=20260630T215959Z")
        assertThat(rule(until = "2026-12-31").getOrThrow()).isEqualTo("FREQ=WEEKLY;UNTIL=20261231T225959Z")
        // The clocks change on 25 October: that day has 25 hours.
        assertThat(rule(until = "2026-10-25").getOrThrow()).isEqualTo("FREQ=WEEKLY;UNTIL=20261025T225959Z")
        assertThat(rule(until = "2026-06-30", start = "2026-05-05", allDay = true).getOrThrow()).isEqualTo("FREQ=WEEKLY;UNTIL=20260630")
        // The day it starts is still allowed.
        assertThat(rule(until = "2026-05-05").isSuccess).isTrue()
    }

    @Test
    fun `refuses what would repeat differently than asked`() {
        assertThat(error(rule(repeat = "hourly"))).startsWith("repeat must be one of")
        assertThat(error(rule(interval = 0))).startsWith("repeat_interval must be")
        assertThat(error(rule(count = 1000))).startsWith("repeat_count must be")
        assertThat(error(rule(until = "2026-06-30", count = 3))).isEqualTo("Pass repeat_until or repeat_count, not both")
        assertThat(error(rule(until = "2026-05-04"))).isEqualTo("repeat_until must not be before start")
        assertThat(error(rule(until = "June"))).startsWith("Invalid repeat_until")
        assertThat(error(rule(repeat = "monthly", days = "tue"))).isEqualTo("repeat_days needs repeat weekly")
        assertThat(error(rule(days = "tue,foo"))).startsWith("Unknown day 'foo'")
        assertThat(error(rule(days = " , "))).startsWith("repeat_days must name")
        assertThat(error(rule(days = "mon,wed"))).startsWith("start is a Tuesday")
    }

    @Test
    fun `the day an all-day event starts on is read in UTC`() {
        assertThat(rule(days = "tue", start = "2026-05-05", allDay = true).getOrThrow()).isEqualTo("FREQ=WEEKLY;BYDAY=TU")
        val farWest = TimeZone.getTimeZone("Pacific/Honolulu")
        val start = CalendarUtils.parseEventTime("2026-05-05", true, farWest)!!
        assertThat(Recurrence.rule("weekly", null, "tue", null, null, start, true, farWest).isSuccess).isTrue()
    }

    @Test
    fun `length is stored as days or seconds`() {
        assertThat(Recurrence.duration(0, 90 * 60_000L, allDay = false)).isEqualTo("P5400S")
        assertThat(Recurrence.duration(0, 2 * 86_400_000L, allDay = true)).isEqualTo("P2D")
    }
}
