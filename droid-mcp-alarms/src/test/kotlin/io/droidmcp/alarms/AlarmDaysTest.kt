package io.droidmcp.alarms

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class AlarmDaysTest {

    private fun short(value: String) = parseDays(value).getOrThrow().map { it.short }

    @Test
    fun `short and full names, any case and order`() {
        assertThat(short("wed, Monday,mon")).containsExactly("mon", "wed").inOrder()
        assertThat(short("")).isEmpty()
        assertThat(short(" , ")).isEmpty()
    }

    @Test
    fun `an unknown day is an error, not a missing day`() {
        assertThat(parseDays("mon,weekdays").exceptionOrNull()?.message).contains("Unknown day 'weekdays'")
    }
}
