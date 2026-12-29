package io.droidmcp.notificationwatch

import android.content.ComponentName
import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.OutputSchema
import io.droidmcp.notification.NotificationEvent
import io.droidmcp.notification.NotificationListenerHolder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class WaitForNotificationToolTest {

    private val tool = WaitForNotificationTool(mockk<Context>(relaxed = true))

    @BeforeEach
    fun setUp() {
        WatchRegistry.clearForTest()
        WatchRegistry.register(WatchSpec("w", null, "Ana", null, 3600, false, System.currentTimeMillis()))
    }

    @AfterEach
    fun tearDown() {
        WatchRegistry.clearForTest()
        NotificationListenerHolder.clear()
        unmockkAll()
    }

    /** Notification access is on, for an app called `host`. */
    private fun allowAccess() {
        NotificationListenerHolder.set(mockk<ComponentName> { every { packageName } returns "host" })
        mockkObject(NotificationWatchTools)
        every { NotificationWatchTools.isNotificationListenerEnabled(any()) } returns true
    }

    private fun arrives(title: String, from: String = "com.x", at: Long = 1) = WatchRegistry.dispatch(
        NotificationEvent(
            key = title, packageName = from, title = title, text = "hi", bigText = null, subText = null, tickerText = null,
            category = null, channelId = null, groupKey = null, isOngoing = false, isClearable = true, channelImportance = 3,
            legacyPriority = 0, postedAt = 1, `when` = at, hasReplyAction = false, actionLabels = emptyList(),
        ),
    )

    @Test
    fun `returns as soon as a match arrives`() = runTest {
        val call = async { tool.execute(mapOf("watch_id" to "w")) }
        runCurrent()
        arrives("Bob")
        runCurrent()
        assertThat(call.isActive).isTrue()
        arrives("Ana")
        val data = call.await().data!!
        assertThat(currentTime).isEqualTo(0)
        assertThat(data["matched"]).isEqualTo(true)
        assertThat(data["count"]).isEqualTo(1)
        assertThat(OutputSchema.violations(tool.outputSchema, data)).isEmpty()
    }

    @Test
    fun `gives up in time, and a match between two calls isn't lost`() = runTest {
        val first = tool.execute(mapOf("watch_id" to "w")).data!!
        assertThat(currentTime).isEqualTo(50_000)
        assertThat(first["matched"]).isEqualTo(false)
        arrives("Ana")
        assertThat(tool.execute(mapOf("watch_id" to first["watch_id"]!!)).data!!["matched"]).isEqualTo(true)
    }

    @Test
    fun `a watch removed meanwhile ends the wait`() = runTest {
        val call = async { tool.execute(mapOf("watch_id" to "w")) }
        runCurrent()
        WatchRegistry.unregister("w")
        assertThat(call.await().errorMessage).contains("watch_not_found")
        assertThat(currentTime).isEqualTo(0)
    }

    @Test
    fun `the same person's next message counts, though it updates the same notification`() = runTest {
        allowAccess()
        val first = async { tool.execute(mapOf("sender_pattern" to "Iva")) }
        runCurrent()
        arrives("Iva")
        val id = first.await().data!!["watch_id"]!!
        // The same message posted again, which apps do too, is not the next one.
        arrives("Iva")
        assertThat(tool.execute(mapOf("watch_id" to id, "wait_seconds" to 1)).data!!["matched"]).isEqualTo(false)
        arrives("Iva", at = 2)
        assertThat(tool.execute(mapOf("watch_id" to id)).data!!["matched"]).isEqualTo(true)
    }

    @Test
    fun `waiting again with the same filter takes the same watch, and a cancelled call leaves none`() = runTest {
        allowAccess()
        val filter = mapOf("keyword" to "hi", "wait_seconds" to 1)
        val id = tool.execute(filter).data!!["watch_id"]
        arrives("Bob")
        val again = tool.execute(filter).data!!
        assertThat(again["watch_id"]).isEqualTo(id)
        // It asks for the next one, not for what came while nobody waited.
        assertThat(again["matched"]).isEqualTo(false)

        val before = WatchRegistry.list().size
        val broken = async { tool.execute(mapOf("keyword" to "other")) }
        runCurrent()
        assertThat(WatchRegistry.list()).hasSize(before + 1)
        broken.cancelAndJoin()
        assertThat(WatchRegistry.list()).hasSize(before)
    }

    @Test
    fun `a wait keeps its watch alive`() = runTest {
        val almostOver = System.currentTimeMillis() - 3_595_000
        WatchRegistry.register(WatchSpec("old", null, "Ana", null, 3600, false, almostOver))
        tool.execute(mapOf("watch_id" to "old"))
        assertThat(WatchRegistry.get("old")!!.expiresAt).isGreaterThan(System.currentTimeMillis() + 600_000)
    }

    @Test
    fun `the host app's own notifications don't match`() = runTest {
        allowAccess()
        arrives("Ana", from = "host")
        assertThat(tool.execute(mapOf("watch_id" to "w")).data!!["matched"]).isEqualTo(false)
    }

    @Test
    fun `needs notification access for a new watch`() = runTest {
        assertThat(tool.execute(mapOf("keyword" to "x")).errorMessage).contains("notification_listener_not_enabled")
    }
}
