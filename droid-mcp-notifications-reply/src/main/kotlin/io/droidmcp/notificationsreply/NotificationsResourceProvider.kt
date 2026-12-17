package io.droidmcp.notificationsreply

import android.content.Context
import io.droidmcp.core.McpResource
import io.droidmcp.core.ResourceContents
import io.droidmcp.core.ResourceProvider

/**
 * The notifications showing right now as one JSON resource, [URI]: what `list_notifications`
 * returns (up to 50, ongoing ones left out). Clients can subscribe to it; the host calls
 * `DroidMcp.notifyResourceUpdated(URI)` when
 * [NotificationListenerBus.changes][io.droidmcp.notification.NotificationListenerBus.changes]
 * emits. Hidden unless `list_notifications` is visible to the client; neither listed nor readable
 * without notification access.
 */
class NotificationsResourceProvider(private val context: Context) : ResourceProvider {

    override val requiredTools = setOf("list_notifications")

    // Nothing without notification access, like the other providers without their permissions.
    override suspend fun list(): List<McpResource> = if (listenerUnavailable(context) != null) emptyList() else listOf(
        McpResource(
            uri = URI,
            name = "notifications",
            title = "Notifications on the phone",
            description = "Every notification showing now, newest first. Subscribe to hear when one arrives or goes away.",
            mimeType = "application/json",
        ),
    )

    override fun handles(uri: String) = uri == URI

    override suspend fun read(uri: String): List<ResourceContents>? {
        if (uri != URI) return null
        val result = ListNotificationsTool(context).execute(mapOf("limit" to LIMIT))
        val data = result.data?.takeIf { result.isSuccess } ?: return null
        return listOf(ResourceContents.json(URI, data))
    }

    companion object {
        const val URI = "droidmcp://notifications/active"
        private const val LIMIT = 50
    }
}
