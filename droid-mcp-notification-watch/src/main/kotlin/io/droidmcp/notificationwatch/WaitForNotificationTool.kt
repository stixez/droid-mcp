package io.droidmcp.notificationwatch

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.callingClient
import io.droidmcp.core.canCallTool
import kotlinx.coroutines.CancellationException

/**
 * Waits for the next notification that matches a filter, or a watch started earlier. It returns
 * after at most 55 seconds, since many MCP clients give up on a call after about a minute; the
 * watch keeps collecting, so calling again with the `watch_id` misses nothing in between. Each wait
 * keeps the watch alive for at least ten minutes more.
 *
 * Needs `watch_notifications` and `poll_notification_watch` to be available to the client too: it
 * does the work of both. Output: `matched`, and the fields of [PollNotificationWatchTool].
 */
class WaitForNotificationTool(private val context: Context) : McpTool {

    override val name = "wait_for_notification"
    override val description = "Wait until a notification arrives from an app (package_name), from a sender (sender_pattern, matched against the title) or containing a keyword, and return it. If matched is false, nothing came yet: call again with the returned watch_id to keep waiting without missing any."
    override val parameters = listOf(
        ToolParameter("watch_id", "Keep waiting on this watch, from an earlier call or watch_notifications. Leave out the filters then.", ParameterType.STRING),
        ToolParameter("package_name", "Filter to a specific app's notifications (exact match against the source package name).", ParameterType.STRING),
        ToolParameter("sender_pattern", "Case-insensitive substring match against the notification title.", ParameterType.STRING),
        ToolParameter("keyword", "Case-insensitive substring match against the notification's text.", ParameterType.STRING),
        ToolParameter("wait_seconds", "How long to wait before returning. Default 50.", ParameterType.INTEGER, minimum = 1.0, maximum = 55.0),
    )
    override val annotations = ToolAnnotations()
    override val outputSchema = OutputSchema.obj {
        boolean("matched")
        watchEvents()
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val missing = listOf("watch_notifications", "poll_notification_watch").firstOrNull { !canCallTool(it) }
        if (missing != null) return ToolResult.error("tool_not_allowed", "wait_for_notification needs $missing, which is off for this client")
        val waitMs = ((params["wait_seconds"] as? Number)?.toInt()?.coerceIn(1, 55) ?: 50) * 1000L
        val given = params["watch_id"]?.toString()?.takeIf { it.isNotBlank() }
        val id = given ?: when (val started = startWatch(context, params - "fire_on_update", WatchSpec.Waiter(callingClient()))) {
            is WatchStart.Started -> started.spec.id
            is WatchStart.Refused -> return started.error
        }
        try {
            WatchRegistry.awaitMatch(id, waitMs)
        } catch (e: CancellationException) {
            // The client never learned the id, so nobody could go on with this watch or end it.
            if (given == null) WatchRegistry.unregister(id)
            throw e
        }
        val result = watchResult(id, clear = true) ?: return ToolResult.error("watch_not_found", null)
        return ToolResult.success(mapOf("matched" to (result["count"] != 0)) + result)
    }
}
