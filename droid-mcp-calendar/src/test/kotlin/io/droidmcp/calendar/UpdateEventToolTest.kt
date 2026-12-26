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

/** What update_event and delete_event write for one-off and recurring events. The provider is a mock that takes everything. */
class UpdateEventToolTest {

    private val written = mutableMapOf<String, Any?>()
    private val deletedIds = mutableListOf<String?>()
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val context = mockk<Context>(relaxed = true).also { every { it.contentResolver } returns resolver }
    private val tool = UpdateEventTool(context)
    private val delete = DeleteEventTool(context)
    private val zone = TimeZone.getDefault()

    private var event: List<Any?>? = null
    private var occurrence: Pair<String, String>? = null
    private var reminders = listOf<Long>()
    private var changedOccurrences = listOf<List<Any?>>()

    /** The provider hid the original occurrence, as it does for a series its server knows. */
    private var hidesOriginal = true
    private var replaced = false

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
            occurrence?.takeIf { millis(it.first) == thirdArg() && !(replaced && hidesOriginal) }?.let { Occurrence(millis(it.first), millis(it.second)) }
        }
        every { resolver.query(any(), any(), any(), any<Array<String>>(), any()) } answers { cursor(secondArg()) }
        every { resolver.update(any(), any(), any(), any()) } returns 1
        every { resolver.delete(any(), any(), any()) } answers {
            deletedIds += firstArg<Uri>().lastPathSegment
            1
        }
        every { resolver.insert(any(), any()) } answers {
            replaced = Events.ORIGINAL_INSTANCE_TIME in written
            uri("77")
        }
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
            Events.ORIGINAL_INSTANCE_TIME in columns -> changedOccurrences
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

    private fun stored(start: String, end: String?, rule: String? = null, originalId: String? = null, zone: String = "Europe/Zagreb", status: Int = Events.STATUS_CONFIRMED, syncId: String? = "abc") {
        event = listOf(5L, "Gym", millis(start), end?.let { millis(it) }, 0, rule, null, Calendars.CAL_ACCESS_OWNER, zone, originalId, status, syncId)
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
    fun `an occurrence of a series that isn't synced stays as it was`() = runTest {
        stored("2026-01-06 18:00", null, rule = "FREQ=WEEKLY", syncId = null)
        occurrence = "2026-05-05 18:00" to "2026-05-05 19:00"
        val moved = update("occurrence_start" to "2026-05-05 18:00", "start" to "2026-05-05 18:30")
        assertThat(moved.errorMessage).contains("isn't synced")
        val deleted = delete.execute(mapOf("event_id" to 5, "occurrence_start" to "2026-05-05 18:00"))
        assertThat(deleted.errorMessage).contains("isn't synced")
        // Not even for a moment: the provider would drop the whole series from the calendar.
        verify(exactly = 0) { resolver.insert(any(), any()) }
        verify(exactly = 0) { resolver.update(any(), any(), any(), any()) }
        verify(exactly = 0) { resolver.delete(any(), any(), any()) }
    }

    @Test
    fun `a replacement that leaves the original in place is taken out again`() = runTest {
        stored("2026-01-06 18:00", null, rule = "FREQ=WEEKLY")
        occurrence = "2026-05-05 18:00" to "2026-05-05 19:00"
        hidesOriginal = false
        val moved = update("occurrence_start" to "2026-05-05 18:00", "start" to "2026-05-05 18:30")
        assertThat(moved.errorMessage).contains("the original occurrence stayed")
        assertThat(deletedIds).containsExactly("77")
    }

    @Test
    fun `a changed occurrence is cancelled, not removed, or the original would come back`() = runTest {
        stored("2026-05-05 20:00", "2026-05-05 21:00", originalId = "3")
        assertThat(delete.execute(mapOf("event_id" to 5)).data).containsAtLeast("deleted", true, "was_recurring", false)
        assertThat(written).containsExactly(Events.STATUS, Events.STATUS_CANCELED)
        verify(exactly = 0) { resolver.delete(any(), any(), any()) }
        // Its row is still there, so asking again must not find it.
        stored("2026-05-05 20:00", "2026-05-05 21:00", originalId = "3", status = Events.STATUS_CANCELED)
        assertThat(delete.execute(mapOf("event_id" to 5)).errorMessage).isEqualTo("Event not found with ID: 5")
    }

    @Test
    fun `ending a series says which changed occurrences stay`() = runTest {
        stored("2026-05-05 18:00", null, rule = "FREQ=WEEKLY")
        changedOccurrences = listOf(
            listOf(70L, "Before", millis("2026-05-13 18:00"), 0, Events.STATUS_CONFIRMED, millis("2026-05-12 18:00")),
            listOf(71L, "Cancelled", millis("2026-06-09 18:00"), 0, Events.STATUS_CANCELED, millis("2026-06-09 18:00")),
            listOf(72L, "After", millis("2026-06-11 18:00"), 0, null, millis("2026-06-09 18:00")),
        )
        val result = update("repeat_until" to "2026-06-01")
        assertThat(result.data!!["changed_occurrences"])
            .isEqualTo(listOf(mapOf("event_id" to 72L, "title" to "After", "start" to "2026-06-11 18:00")))
        assertThat(update("title" to "x").data).doesNotContainKey("changed_occurrences")
    }

    @Test
    fun `days are the ones the user sees, also for an event from another time zone`() = runTest {
        // Tuesday 20:00 in New York.
        stored("2026-05-06 02:00", "2026-05-06 03:00", zone = "America/New_York")
        assertThat(update("repeat" to "weekly", "repeat_days" to "wed,sun", "repeat_until" to "2026-05-31").errorMessage).isNull()
        assertThat(written[Events.RRULE]).isEqualTo("FREQ=WEEKLY;UNTIL=20260531T215959Z;BYDAY=TU,SA")
        assertThat(update("repeat" to "weekly", "repeat_days" to "tue").errorMessage).startsWith("start is a Wednesday")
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
        // The provider works out the occurrences again only when it gets a start.
        val start = millis("2026-05-05 18:00")
        update("repeat_until" to "2026-06-30")
        assertThat(written).containsExactly(Events.RRULE, "FREQ=WEEKLY;BYDAY=TU;UNTIL=20260630T215959Z", Events.DTSTART, start)
        written.clear()
        update("repeat" to "monthly")
        assertThat(written).containsExactly(Events.RRULE, "FREQ=MONTHLY", Events.DTSTART, start)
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
