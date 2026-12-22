package io.droidmcp.healthconnect

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneOffset

class HealthConnectLogicTest {

    private val today = LocalDate.of(2026, 12, 22)

    private fun parse(vararg params: Pair<String, Any>, defaultDays: Long = 7, maxDays: Long = 31) =
        DateRange.parse(mapOf(*params), defaultDays, maxDays, today)

    @Test
    fun `without dates the range is the default number of days up to today`() {
        assertThat(parse().getOrThrow()).isEqualTo(DateRange(LocalDate.of(2026, 12, 16), today))
        assertThat(parse(defaultDays = 1).getOrThrow()).isEqualTo(DateRange(today, today))
    }

    @Test
    fun `one date alone works`() {
        assertThat(parse("start_date" to "2026-12-20").getOrThrow().days).isEqualTo(3)
        assertThat(parse("end_date" to "2026-03-01", defaultDays = 2).getOrThrow().start).isEqualTo(LocalDate.of(2026, 2, 28))
    }

    @Test
    fun `impossible, reversed and too long ranges are refused`() {
        assertThat(parse("start_date" to "2026-02-30").exceptionOrNull()).hasMessageThat().contains("start_date")
        assertThat(parse("end_date" to "22.12.2026").exceptionOrNull()).hasMessageThat().contains("end_date")
        assertThat(parse("start_date" to "2026-12-23").exceptionOrNull()).hasMessageThat().contains("after")
        assertThat(parse("start_date" to "2026-11-22").getOrThrow().days).isEqualTo(31)
        assertThat(parse("start_date" to "2026-11-21").exceptionOrNull()).hasMessageThat().contains("31 days")
    }

    @Test
    fun `a night belongs to the day it ends`() {
        val offset = ZoneOffset.ofHours(1)
        val morning = today.atTime(7, 0).toInstant(offset)
        assertThat(endsIn(DateRange(today, today), morning, offset)).isTrue()
        assertThat(endsIn(DateRange(today.minusDays(1), today.minusDays(1)), morning, offset)).isFalse()
        // 00:30 there is still the day before in UTC.
        assertThat(endsIn(DateRange(today, today), today.atTime(0, 30).toInstant(offset), offset)).isTrue()
    }

    @Test
    fun `days Health Connect may have left out are named`() {
        val old = DateRange(today.minusDays(60), today.minusDays(50))
        assertThat(old.incompleteBefore(historyAllowed = false, today)).isEqualTo(LocalDate.of(2026, 11, 23))
        assertThat(old.incompleteBefore(historyAllowed = true, today)).isNull()
        assertThat(DateRange(today.minusDays(29), today).incompleteBefore(historyAllowed = false, today)).isNull()
    }

    @Test
    fun `stage times are added up before rounding`() {
        val stages = listOf("deep" to Duration.ofSeconds(40), "rem" to Duration.ofMinutes(5), "deep" to Duration.ofSeconds(50))
        assertThat(ReadHealthRecordsTool.minutesByStage(stages)).containsExactly("deep", 2L, "rem", 5L)
    }

    @Test
    fun `distance is a total only, never a record type`() {
        assertThat(ReadHealthRecordsTool.TYPES.keys).containsExactly("steps", "sleep", "heart_rate", "exercise", "weight")
    }

    @Test
    fun `below Android 14 nothing is asked for`() {
        assertThat(HealthConnectTools.isSupported()).isFalse() // unit tests see API 0
        assertThat(HealthConnectTools.requiredPermissions()).isEmpty()
        assertThat(HealthConnectTools.optionalPermissions()).isEmpty()
    }
}
