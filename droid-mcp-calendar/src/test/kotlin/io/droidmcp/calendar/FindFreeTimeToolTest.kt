package io.droidmcp.calendar

import android.provider.CalendarContract
import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

class FindFreeTimeToolTest {

    private val zone = ZoneId.of("Europe/Zagreb")

    private fun at(text: String): Instant = LocalDateTime.parse(text).atZone(zone).toInstant()

    private fun span(from: String, to: String) = Span(at(from), at(to))

    @Test
    fun `gaps around overlapping, nested and touching events`() {
        val window = listOf(span("2026-12-30T09:00", "2026-12-30T17:00"))
        val busy = listOf(
            span("2026-12-30T13:00", "2026-12-30T14:00"),
            span("2026-12-30T08:00", "2026-12-30T09:30"),
            span("2026-12-30T10:00", "2026-12-30T12:00"),
            span("2026-12-30T10:30", "2026-12-30T11:00"),
            span("2026-12-30T12:00", "2026-12-30T12:45"),
            span("2026-12-30T16:00", "2026-12-30T18:00"),
        )
        assertThat(freeSpans(window, busy, 30)).containsExactly(
            span("2026-12-30T09:30", "2026-12-30T10:00"),
            span("2026-12-30T14:00", "2026-12-30T16:00"),
        ).inOrder()
        assertThat(freeSpans(window, emptyList(), 30)).isEqualTo(window)
        assertThat(freeSpans(window, listOf(span("2026-12-29T00:00", "2027-01-01T00:00")), 5)).isEmpty()
    }

    @Test
    fun `times of day, and days on which the clock changes`() {
        assertThat(minuteOfDay(null, 540)).isEqualTo(540)
        assertThat(minuteOfDay("8:05", 0)).isEqualTo(485)
        assertThat(minuteOfDay("24:00", 0)).isEqualTo(1440)
        listOf("25:00", "9", "12:60", "noon").forEach { assertThat(minuteOfDay(it, 0)).isNull() }
        // On 29 March 2026 the clock skips from 2:00 to 3:00: nine o'clock is still nine o'clock.
        assertThat(instant(LocalDate.of(2026, 3, 29), 540, zone)).isEqualTo(at("2026-03-29T09:00"))
    }

    private fun tool(now: String, vararg events: CalendarBlock) =
        FindFreeTimeTool({ LocalDateTime.parse(now).atZone(zone) }) { _, _ -> events.toList() }

    @Suppress("UNCHECKED_CAST")
    private fun ToolResult.slots() = (data!!["slots"] as List<Map<String, Any?>>).map { "${it["start"]} ${it["minutes"]}" }

    @Test
    fun `counts only what makes the user busy, and starts from now`() = runTest {
        val tool = tool(
            "2026-12-30T09:59:30",
            CalendarBlock("Meeting", at("2026-12-30T11:00"), at("2026-12-30T12:00")),
            CalendarBlock("Marked free", at("2026-12-30T13:00"), at("2026-12-30T14:00"), availability = CalendarContract.Events.AVAILABILITY_FREE),
            CalendarBlock("Cancelled", at("2026-12-30T13:00"), at("2026-12-30T14:00"), status = CalendarContract.Events.STATUS_CANCELED),
            CalendarBlock("Declined", at("2026-12-30T13:00"), at("2026-12-30T14:00"), selfStatus = CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED),
            CalendarBlock(
                "Holiday", LocalDate.of(2026, 12, 30).atStartOfDay(ZoneOffset.UTC).toInstant(),
                LocalDate.of(2027, 1, 1).atStartOfDay(ZoneOffset.UTC).toInstant(), allDay = true,
            ),
        )
        val result = tool.execute(emptyMap())
        assertThat(result.slots()).containsExactly("2026-12-30 10:00 60", "2026-12-30 12:00 300").inOrder()
        assertThat(result.data!!["all_day_events"])
            .isEqualTo(listOf(mapOf("title" to "Holiday", "start_date" to "2026-12-30", "end_date" to "2026-12-31")))
        assertThat(OutputSchema.violations(tool.outputSchema, result.data)).isEmpty()
    }

    @Test
    fun `several days, weekends and the limit`() = runTest {
        // 1 January 2027 is a Friday.
        val week = mapOf("start_date" to "2027-01-01", "end_date" to "2027-01-04", "day_start" to "18:00", "day_end" to "24:00")
        assertThat(tool("2026-12-30T10:00").execute(week + ("skip_weekends" to true)).slots())
            .containsExactly("2027-01-01 18:00 360", "2027-01-04 18:00 360").inOrder()
        val limited = tool("2026-12-30T10:00").execute(week + ("limit" to 1)).data!!
        assertThat(limited["count"]).isEqualTo(1)
        assertThat(limited["more"]).isEqualTo(true)
        assertThat(tool("2027-02-01T10:00").execute(week).slots()).isEmpty()
    }

    @Test
    fun `refuses dates and times it can't read`() = runTest {
        suspend fun error(vararg params: Pair<String, Any>) = tool("2026-12-30T10:00").execute(mapOf(*params)).errorMessage.orEmpty()
        assertThat(error("start_date" to "2026-02-30")).contains("start_date")
        assertThat(error("start_date" to "2026-12-30", "end_date" to "2026-12-29")).contains("before")
        assertThat(error("start_date" to "2026-12-01", "end_date" to "2027-01-01")).contains("31 days")
        assertThat(error("day_start" to "9am")).contains("day_start")
        assertThat(error("day_start" to "17:00")).contains("after day_start")
    }
}
