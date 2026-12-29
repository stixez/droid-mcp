package io.droidmcp.notificationwatch

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.notification.NotificationListenerHolder

/**
 * Registers a filter against the live notification stream in [WatchRegistry], returning a
 * `watch_id` for later [PollNotificationWatchTool] / [ListNotificationWatchesTool] /
 * [UnwatchNotificationsTool] calls. Matched events are buffered per watch (up to
 * [WatchRegistry.MAX_BUFFERED_EVENTS]) and retrieved with `poll_notification_watch`. At most
 * [WatchRegistry.MAX_WATCHES] watches may be active at once, else `too_many_watches`.
 * Requires the listener service bound and notification listener access granted, else
 * `notification_listener_not_enabled`. At least one of `package_name` (exact match),
 * `sender_pattern` (substring on title), or `keyword` (substring on text/bigText/subText/
 * ticker) is required — supplying none is `invalid_filter`; supplying several AND-combines.
 * `sender_pattern` and `keyword` match case-insensitively. `ttl_seconds` (clamped 60-86400, default 3600)
 * auto-expires the watch; `fire_on_update` (default `false`) controls whether subsequent
 * updates to an already-matched notification key fire again. Output: `watch_id`, `expires_at`,
 * the effective `ttl_seconds`, and `fire_on_update`.
 */
class WatchNotificationsTool(private val context: Context) : McpTool {

    override val name = "watch_notifications"
    override val description = "Start watching for new notifications from an app (package_name), from a sender (sender_pattern, matched against the title) or containing a keyword. Returns a watch_id; collect matches later with poll_notification_watch. Sees only notifications posted after the watch starts."
    override val parameters = listOf(
        ToolParameter("package_name", "Filter to a specific app's notifications (exact match against the source package name).", ParameterType.STRING, required = false),
        ToolParameter("sender_pattern", "Case-insensitive substring match against the notification title.", ParameterType.STRING, required = false),
        ToolParameter("keyword", "Case-insensitive substring match against text / bigText / subText / tickerText.", ParameterType.STRING, required = false),
        ToolParameter("ttl_seconds", "Watch lifetime in seconds (60-86400, default 3600). Watch is auto-removed when it expires.", ParameterType.INTEGER, required = false, minimum = 60.0, maximum = 86400.0),
        ToolParameter("fire_on_update", "When true, fire again on every update of the same notification key. Default false.", ParameterType.BOOLEAN, required = false),
    )
    override val annotations = ToolAnnotations()
    override val outputSchema = OutputSchema.obj {
        string("watch_id")
        integer("expires_at", "Epoch millis")
        integer("ttl_seconds")
        boolean("fire_on_update")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val spec = when (val started = startWatch(context, params, waiter = null)) {
            is WatchStart.Started -> started.spec
            is WatchStart.Refused -> return started.error
        }

        return ToolResult.success(mapOf(
            "watch_id" to spec.id,
            "expires_at" to spec.expiresAt,
            "ttl_seconds" to spec.ttlSeconds,
            "fire_on_update" to spec.fireOnUpdate,
        ))
    }
}

internal sealed interface WatchStart {
    data class Started(val spec: WatchSpec) : WatchStart
    data class Refused(val error: ToolResult) : WatchStart
}

/**
 * Registers a watch from the filter arguments that watch_notifications and wait_for_notification
 * share; [waiter] is set by the latter. A waiting client gets every update of a notification too:
 * chat apps put a person's next message into the notification that is already there.
 */
internal fun startWatch(context: Context, params: Map<String, Any>, waiter: WatchSpec.Waiter?): WatchStart {
    if (NotificationListenerHolder.componentName == null) {
        return WatchStart.Refused(ToolResult.error("notification_listener_not_enabled", null))
    }
    if (!NotificationWatchTools.isNotificationListenerEnabled(context)) {
        return WatchStart.Refused(ToolResult.error("notification_listener_not_enabled", null))
    }

    val pkg = (params["package_name"] as? String)?.takeIf { it.isNotBlank() }
    val sender = (params["sender_pattern"] as? String)?.takeIf { it.isNotBlank() }
    val keyword = (params["keyword"] as? String)?.takeIf { it.isNotBlank() }
    if (pkg == null && sender == null && keyword == null) {
        return WatchStart.Refused(ToolResult.error("invalid_filter", "at least one of package_name, sender_pattern, keyword is required"))
    }

    val ttl = (params["ttl_seconds"] as? Number)?.toInt()?.coerceIn(60, 86_400) ?: 3600
    val fireOnUpdate = (params["fire_on_update"] as? Boolean) ?: (waiter != null)

    val spec = WatchSpec(
        id = WatchRegistry.newWatchId(),
        packageName = pkg,
        senderPattern = sender,
        keyword = keyword,
        ttlSeconds = ttl,
        fireOnUpdate = fireOnUpdate,
        createdAt = System.currentTimeMillis(),
        waiter = waiter,
    )
    val registered = if (waiter != null) WatchRegistry.registerWaiter(spec) else spec.takeIf(WatchRegistry::register)
    if (registered == null) {
        return WatchStart.Refused(ToolResult.error(
            "too_many_watches",
            "at most ${WatchRegistry.MAX_WATCHES} watches may be active; unwatch_notifications some first",
        ))
    }
    return WatchStart.Started(registered)
}
