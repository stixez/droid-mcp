package io.droidmcp.calendar

import com.google.common.truth.Truth.assertThat
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

/** Input validation of update_event / delete_event (a relaxed Context's provider finds no rows). */
class CalendarWriteToolsTest {

    private val update = UpdateEventTool(mockk(relaxed = true))
    private val delete = DeleteEventTool(mockk(relaxed = true))

    @Test
    fun `update_event validates event_id and requires a field`() = runTest {
        assertThat(update.execute(emptyMap()).errorMessage).contains("event_id is required")
        assertThat(update.execute(mapOf("event_id" to 0, "title" to "x")).errorMessage).contains("event_id is required")
        assertThat(update.execute(mapOf("event_id" to 5)).errorMessage).startsWith("Nothing to update")
        assertThat(update.execute(mapOf("event_id" to 5, "title" to "  ")).errorMessage).isEqualTo("title must not be blank")
        assertThat(update.execute(mapOf("event_id" to 5, "all_day" to "yes")).errorMessage).isEqualTo("all_day must be true or false")
    }

    @Test
    fun `update_event and delete_event report missing events`() = runTest {
        assertThat(update.execute(mapOf("event_id" to 5, "title" to "New")).errorMessage).isEqualTo("Event not found with ID: 5")
        assertThat(delete.execute(mapOf("event_id" to "5")).errorMessage).isEqualTo("Event not found with ID: 5")
        assertThat(delete.execute(mapOf("event_id" to "abc")).errorMessage).contains("event_id is required")
    }

    @Test
    fun `create_event refuses an unknown or malformed calendar`() = runTest {
        val create = CreateEventTool(mockk(relaxed = true))
        val event = mapOf("title" to "Lunch", "start" to "2026-05-01 12:00", "end" to "2026-05-01 13:00")
        assertThat(create.execute(event + ("calendar_id" to 99)).errorMessage).startsWith("Calendar not found with ID: 99")
        assertThat(create.execute(event + ("calendar_id" to "work")).errorMessage).startsWith("calendar_id must be")
    }

    @Test
    fun `create_event checks dates, repeats and reminders first`() = runTest {
        val create = CreateEventTool(mockk(relaxed = true))
        val timed = mapOf("title" to "Gym", "start" to "2026-05-05 18:00", "end" to "2026-05-05 19:00")
        val allDay = mapOf("title" to "Trip", "start" to "2026-05-05", "end" to "2026-05-06", "all_day" to true)
        suspend fun error(event: Map<String, Any>, vararg more: Pair<String, Any>) = create.execute(event + more).errorMessage
        assertThat(error(timed, "all_day" to true)).startsWith("Invalid start")
        assertThat(error(timed, "all_day" to "yes")).isEqualTo("all_day must be true or false")
        assertThat(error(allDay - "all_day")).startsWith("Invalid start")
        assertThat(error(allDay, "end" to "2026-05-05")).startsWith("end must be after start: for all-day")
        assertThat(error(timed, "repeat" to "sometimes")).startsWith("repeat must be one of")
        assertThat(error(timed, "repeat" to "daily", "repeat_count" to "many")).isEqualTo("repeat_count must be a whole number")
        assertThat(error(timed, "reminder_minutes" to 50_000)).startsWith("reminder_minutes must be")
        // Everything checks out, so it gets as far as looking for a calendar.
        assertThat(error(allDay, "repeat" to "yearly", "reminder_minutes" to 0)).isEqualTo("No writable calendar found on device")
    }

    @Test
    fun `write tools advertise destructive and idempotent hints`() {
        listOf(update, delete).forEach {
            assertThat(it.annotations.destructiveHint).isTrue()
            assertThat(it.annotations.idempotentHint).isTrue()
            assertThat(it.annotations.readOnlyHint).isFalse()
        }
    }
}
