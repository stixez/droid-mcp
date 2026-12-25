package io.droidmcp.calendar

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import java.util.TimeZone
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** What update_event writes for one-off and recurring events. The provider is a mock that takes everything. */
class UpdateEventToolTest {

    private val written = mutableMapOf<String, Any?>()
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true).also { every { it.contentResolver } returns resolver }
    private val tool = UpdateEventTool(context)
    private val zone = TimeZone.getDefault()

    private var event: List<Any?>? = null
    private var occurrence: Pair<String, String>? = null
    private var reminders = listOf<Long>()

    @BeforeEach
    fun setUp() {
        TimeZone.setDefault(TimeZone.getTimeZone("Europe/Zagreb"))
        mockkConstructor(ContentValues::class)
        every { anyConstructed<ContentValues>().put(any(), any<String>()) } answers { written[firstArg()] = secondArg<String>() }
        every { anyConstructed<ContentValues>().put(any(), any<Long>()) } answers { written[firstArg()] = secondArg<Long>() }
        every { anyConstructed<ContentValues>().put(any(), any<Int>()) } answers { written[firstArg()] = secondArg<Int>() }
        every { anyConstructed<ContentValues>().putNull(any()) } answers { written[firstArg()] = null }
        every { anyConstructed<ContentValues>().size() } answers { written.size }
        mockkStatic(ContentUris::class)
        every { ContentUris.withAppendedId(any(), any()) } answers { uri(secondArg<Long>().toString()) }
        every { ContentUris.appendId(any(), any()) } answers { firstArg() }
        // Its address is built from a constant that unit tests don't have.
        mockkObject(CalendarUtils)
        every { CalendarUtils.findOccurrence(any(), 5L, any()) } answers {
            occurrence?.takeIf { millis(it.first) == thirdArg() }?.let { Occurrence(millis(it.first), millis(it.second)) }
        }
        every { resolver.query(any(), any(), any(), any<Array<String>>(), any()) } answers { cursor(secondArg()) }
        every { resolver.update(any(), any(), any(), any()) } returns 1
        every { resolver.insert(any(), any()) } returns uri("77")
    }

    @AfterEach
    fun tearDown() {
        unmockkAll()
        TimeZone.setDefault(zone)
    }

    private fun uri(id: String) = mockk<Uri>(relaxed = true).also { every { it.lastPathSegment } returns id }

    private fun millis(time: String, allDay: Boolean = false) = CalendarUtils.parseEventTime(time, allDay)!!

    /** The rows a query with these columns finds. */
    private fun cursor(columns: Array<String>): Cursor {
        val rows: List<List<Any?>> = when {
            Events.TITLE in columns -> listOfNotNull(event)
            else -> reminders.map { listOf(it) }
        }
        var row = -1
        return mockk<Cursor>(relaxed = true).also { c ->
            every { c.moveToNext() } answers { ++row < rows.size }
            every { c.moveToFirst() } answers { row = 0; rows.isNotEmpty() }
            every { c.getString(any()) } answers { rows[row][firstArg()] as String? }
            every { c.getLong(any()) } answers { rows[row][firstArg()] as Long }
            every { c.getInt(any()) } answers { rows[row][firstArg()] as Int }
            every { c.isNull(any()) } answers { rows[row][firstArg()] == null }
        }
    }

    private fun stored(start: String, end: String?, rule: String? = null, originalId: String? = null) {
        event = listOf(5L, "Gym", millis(start), end?.let { millis(it) }, 0, rule, null, Calendars.CAL_ACCESS_OWNER, "Europe/Zagreb", originalId)
    }

    private suspend fun update(vararg params: Pair<String, Any>) = tool.execute(mapOf("event_id" to 5, *params))

    @Test
    fun `one occurrence moves on its own, with its length instead of an end`() = runTest {
        stored("2026-01-06 18:00", null, rule = "FREQ=WEEKLY")
        occurrence = "2026-05-05 18:00" to "2026-05-05 19:00"
        val result = update("occurrence_start" to "2026-05-05 18:00", "start" to "2026-05-05 20:00", "end" to "2026-05-05 21:30", "title" to "Late gym")
        assertThat(result.errorMessage).isNull()
        assertThat(written).containsExactly(
            Events.ORIGINAL_INSTANCE_TIME, millis("2026-05-05 18:00"),
            Events.TITLE, "Late gym",
            Events.DTSTART, millis("2026-05-05 20:00"),
            Events.DURATION, "P5400S",
        )
        verify(exactly = 0) { resolver.update(any(), any(), any(), any()) }
        assertThat(result.data).containsAtLeast(
            "event_id", 5L, "occurrence_event_id", 77L, "start", "2026-05-05 20:00", "end", "2026-05-05 21:30", "title", "Late gym",
        )
    }

    @Test
    fun `one occurrence is refused what only a series can have`() = runTest {
        stored("2026-01-06 18:00", null, rule = "FREQ=WEEKLY")
        occurrence = "2026-05-05 18:00" to "2026-05-05 19:00"
        val which = "occurrence_start" to "2026-05-05 18:00"
        assertThat(update(which, "repeat" to "daily").errorMessage).startsWith("One occurrence can't repeat")
        assertThat(update(which, "all_day" to true).errorMessage).startsWith("all_day can't be changed")
        assertThat(update(which, "end" to "2026-05-05 17:00").errorMessage).startsWith("end must be after")
        occurrence = null
        assertThat(update(which, "title" to "x").errorMessage).startsWith("Event 5 has no occurrence")
        stored("2026-05-05 18:00", "2026-05-05 19:00")
        assertThat(update(which, "title" to "x").errorMessage).startsWith("Event 5 is not recurring")
        verify(exactly = 0) { resolver.insert(any(), any()) }
    }

    @Test
    fun `a one-off event starts to repeat`() = runTest {
        stored("2026-05-05 18:00", "2026-05-05 19:00")
        val result = update("repeat" to "weekly", "repeat_days" to "tue,thu")
        assertThat(written).containsExactly(
            Events.RRULE, "FREQ=WEEKLY;BYDAY=TU,TH",
            Events.DTSTART, millis("2026-05-05 18:00"),
            Events.DURATION, "P3600S",
            Events.DTEND, null,
        )
        assertThat(result.data).containsAtLeast("recurrence_rule", "FREQ=WEEKLY;BYDAY=TU,TH", "end", null)
        assertThat(result.data!!["updated_fields"]).isEqualTo(listOf("repeat", "repeat_days"))
    }

    @Test
    fun `a series changes how it repeats or when it ends, but not its times`() = runTest {
        stored("2026-05-05 18:00", null, rule = "FREQ=WEEKLY;BYDAY=TU")
        update("repeat_until" to "2026-06-30")
        assertThat(written).containsExactly(Events.RRULE, "FREQ=WEEKLY;BYDAY=TU;UNTIL=20260630T215959Z")
        written.clear()
        update("repeat" to "monthly")
        assertThat(written).containsExactly(Events.RRULE, "FREQ=MONTHLY")
        assertThat(update("start" to "2026-05-05 20:00", "end" to "2026-05-05 21:00").errorMessage).contains("Pass occurrence_start")
        assertThat(update("repeat" to "weekly", "repeat_days" to "wed").errorMessage).contains("end it with repeat_until")
        assertThat(update("repeat_days" to "tue").errorMessage).isEqualTo("repeat_days needs repeat")
    }

    @Test
    fun `a changed occurrence can't repeat`() = runTest {
        stored("2026-05-05 18:00", "2026-05-05 19:00", originalId = "3")
        assertThat(update("repeat" to "weekly").errorMessage).contains("one changed occurrence")
    }

    @Test
    fun `a reminder replaces the others, and -1 only removes them`() = runTest {
        stored("2026-05-05 18:00", "2026-05-05 19:00")
        reminders = listOf(8L, 9L)
        assertThat(update("reminder_minutes" to 30).data).containsAtLeast("reminder_set", true, "updated_fields", listOf("reminder_minutes"))
        assertThat(written).containsAtLeast(Reminders.EVENT_ID, 5L, Reminders.MINUTES, 30)
        verify(exactly = 1) { resolver.insert(any(), any()) }
        verify(exactly = 2) { resolver.delete(any(), null, null) }
        update("reminder_minutes" to -1)
        verify(exactly = 1) { resolver.insert(any(), any()) }
        verify(exactly = 4) { resolver.delete(any(), null, null) }
        assertThat(update("reminder_minutes" to -2).errorMessage).startsWith("reminder_minutes must be")
    }

    @Test
    fun `a refused reminder keeps the old ones and is reported`() = runTest {
        stored("2026-05-05 18:00", "2026-05-05 19:00")
        reminders = listOf(8L)
        every { resolver.insert(any(), any()) } returns null
        assertThat(update("reminder_minutes" to 30).errorMessage).startsWith("Failed to change the reminder")
        assertThat(update("reminder_minutes" to 30, "title" to "x").data).containsAtLeast("reminder_set", false, "updated_fields", listOf("title"))
        verify(exactly = 0) { resolver.delete(any(), any(), any()) }
    }
}
