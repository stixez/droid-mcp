package io.droidmcp.notificationsreply

import android.content.Context
import com.google.common.truth.Truth.assertThat
import io.droidmcp.notification.NotificationListenerHolder
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class NotificationsResourceProviderTest {

    private val provider = NotificationsResourceProvider(mockk<Context>(relaxed = true))

    @BeforeEach
    fun reset() = NotificationListenerHolder.clear()

    @Test
    fun `one resource, gated on list_notifications`() = runTest {
        assertThat(provider.requiredTools).containsExactly("list_notifications")
        assertThat(provider.handles(NotificationsResourceProvider.URI)).isTrue()
        assertThat(provider.handles("droidmcp://notifications/other")).isFalse()
    }

    @Test
    fun `neither listed nor readable without the listener, instead of throwing`() = runTest {
        assertThat(provider.list()).isEmpty()
        assertThat(provider.read(NotificationsResourceProvider.URI)).isNull()
        assertThat(provider.read("droidmcp://elsewhere")).isNull()
    }
}
