package io.droidmcp.notificationsreply

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool
import io.droidmcp.core.support.AppLabels
import io.droidmcp.notification.NotificationHistory
import io.droidmcp.notification.NotificationStore
import io.droidmcp.notification.PastNotification

/**
 * Lists the notifications [NotificationHistory] kept over the last 24 hours, dismissed ones
 * included. An error while the host hasn't started the history, without notification access, or for
 * a client that may not use `list_notifications`: this shows the same content.
 */
class ListNotificationHistoryTool(private val context: Context) : McpTool {

    override val name = "list_notification_history"
    override val description = "List notifications that arrived in the last 24 hours, including ones already dismissed, newest first. Returns each one's app, title, text and time; ones that look like they hold a one-time code are never kept. Use list_notifications for what is showing now and to reply or act."
    override val parameters = listOf(
        ToolParameter("limit", "Maximum notifications to return (1-100, default 20).", ParameterType.INTEGER, required = false, minimum = 1.0, maximum = 100.0),
        ToolParameter("package_name", "Only return notifications from this app, e.g. com.whatsapp.", ParameterType.STRING, required = false),
        ToolParameter("query", "Only return notifications whose title or text contains this, ignoring case.", ParameterType.STRING, required = false),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("count")
        boolean("has_more", "More matched than limit allowed")
        array("notifications") {
            string("key")
            string("package_name")
            string("app_label", nullable = true)
            string("title", nullable = true)
            string("text", nullable = true)
            string("category", nullable = true)
            integer("posted_at", "Epoch millis")
            boolean("is_showing", "Still on the phone, so key works with the other notification tools")
        }
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        if (!canCallTool("list_notifications")) return ToolResult.error("Not available without list_notifications, which shows the same content.")
        if (!NotificationsReplyTools.isNotificationListenerEnabled(context)) {
            return ToolResult.error("Notification listener access not granted. Enable it in Settings > Apps > Special access > Notification access.")
        }
        val kept = NotificationHistory.list() ?: return ToolResult.error("Notification history is off. The user turns it on in the app; it starts empty.")

        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 20
        val matching = select(kept, params["package_name"]?.toString(), params["query"]?.toString())
        val labels = AppLabels(context.packageManager)
        val showing = NotificationStore.eventSnapshot().associate { it.key to it.postedAt }
        val items = matching.take(limit).map {
            mapOf(
                "key" to it.key,
                "package_name" to it.packageName,
                "app_label" to labels.labelFor(it.packageName),
                "title" to it.title,
                "text" to it.text,
                "category" to it.category,
                "posted_at" to it.postedAt,
                // A later message can reuse the key; the time tells them apart.
                "is_showing" to (showing[it.key] == it.postedAt),
            )
        }
        return ToolResult.success(mapOf(
            "count" to items.size,
            "has_more" to (matching.size > items.size),
            "notifications" to items,
        ))
    }

    internal companion object {
        fun select(kept: List<PastNotification>, packageName: String?, query: String?): List<PastNotification> {
            val app = packageName?.takeIf { it.isNotBlank() }
            val words = query?.trim()?.takeIf { it.isNotEmpty() }
            return kept.filter { n ->
                (app == null || n.packageName == app) &&
                    (words == null || n.title?.contains(words, ignoreCase = true) == true || n.text?.contains(words, ignoreCase = true) == true)
            }
        }
    }
}
