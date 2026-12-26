package io.droidmcp.notificationsreply

import android.app.NotificationManager
import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.droidmcp.notification.NotificationHistory
import io.droidmcp.notification.NotificationListenerHolder
import io.droidmcp.notification.PastNotification
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class ListNotificationHistoryToolTest {

    private val context: Context = mockk(relaxed = true)
    private val tool = ListNotificationHistoryTool(context)

    private val kept = listOf(
        PastNotification("c", "com.chat", "Ana", "See you at the station", "msg", 3),
        PastNotification("b", "com.mail", "Invoice", null, null, 2),
        PastNotification("a", "com.chat", "Marko", "Bring the invoice", "msg", 1),
    )

    @BeforeEach
    fun access() {
        NotificationListenerHolder.set(mockk(relaxed = true))
        val nm = mockk<NotificationManager> { every { isNotificationListenerAccessGranted(any()) } returns true }
        every { context.getSystemService(Context.NOTIFICATION_SERVICE) } returns nm
        mockkObject(NotificationHistory)
        every { NotificationHistory.list() } returns kept
    }

    @AfterEach
    fun cleanup() {
        unmockkObject(NotificationHistory)
        NotificationListenerHolder.clear()
    }

    @Test
    fun `says when it's off or has no access`() = runTest {
        every { NotificationHistory.list() } returns null
        assertThat(tool.execute(emptyMap()).errorMessage).startsWith("Notification history is off")
        NotificationListenerHolder.clear()
        assertThat(tool.execute(emptyMap()).errorMessage).startsWith("Notification listener access not granted")
    }

    @Test
    fun `returns newest first and says when there's more`() = runTest {
        val all = tool.execute(emptyMap()).data!!
        assertThat(all["count"]).isEqualTo(3)
        assertThat(all["has_more"]).isEqualTo(false)
        val one = tool.execute(mapOf("limit" to 1)).data!!
        assertThat(one["has_more"]).isEqualTo(true)
        @Suppress("UNCHECKED_CAST")
        val item = (one["notifications"] as List<Map<String, Any?>>).single()
        assertThat(item["key"]).isEqualTo("c")
        assertThat(item["is_showing"]).isEqualTo(false)
        assertThat(item.keys).containsExactly("key", "package_name", "app_label", "title", "text", "category", "posted_at", "is_showing")
    }

    @Test
    fun `marks the ones still showing`() = runTest {
        every { NotificationHistory.stillShowing(kept) } returns setOf(kept[1])
        @Suppress("UNCHECKED_CAST")
        val items = tool.execute(emptyMap()).data!!["notifications"] as List<Map<String, Any?>>
        assertThat(items.filter { it["is_showing"] == true }.map { it["key"] }).containsExactly("b")
    }

    @Test
    fun `filters by app and by words in title or text`() {
        fun keys(app: String?, query: String?) = ListNotificationHistoryTool.select(kept, app, query).map { it.key }
        assertThat(keys(null, "INVOICE")).containsExactly("b", "a").inOrder()
        assertThat(keys("com.chat", "invoice")).containsExactly("a")
        assertThat(keys(" ", "")).hasSize(3)
    }
}
