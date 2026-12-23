package io.droidmcp.accessibility

import android.accessibilityservice.GestureDescription
import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.support.ScreenChangeSupport

/**
 * `long_press` — dispatch a long-press gesture (a held stroke via [tapPath]) at
 * the given screen coordinates and await completion.
 *
 * Params: required `x`, `y` (screen pixels; non-negative, non-NaN);
 * `duration_ms` (optional hold, clamped 100–5000ms, default 800).
 *
 * On success returns `success = true`, `x`, `y`, `duration_ms`. Error codes:
 * `accessibility_not_enabled` (service not bound), `invalid_coords`
 * (non-numeric / negative / NaN), `gesture_failed` (dispatch cancelled or
 * rejected).
 */
class LongPressTool(private val context: Context) : McpTool {

    override val name = "long_press"
    override val description = "Long-press at screen coordinates for `duration_ms` (default 800 ms). Prefer long_click_node when the element can be matched."
    override val parameters = listOf(
        ToolParameter("x", "Screen X coordinate in pixels.", ParameterType.NUMBER, required = true, minimum = 0.0),
        ToolParameter("y", "Screen Y coordinate in pixels.", ParameterType.NUMBER, required = true, minimum = 0.0),
        ToolParameter("duration_ms", "Hold duration in milliseconds (100-5000, default 800).", ParameterType.INTEGER, required = false, minimum = 100.0, maximum = 5000.0),
        ScreenChangeSupport.PARAMETER,
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        number("x")
        number("y")
        integer("duration_ms")
        ScreenChangeSupport.field(this)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult = ScreenChanges.around(params) { act(params) }

    private suspend fun act(params: Map<String, Any>): ToolResult {
        val svc = AccessibilityServiceHolder.service
            ?: return ToolResult.error("accessibility_not_enabled", null)
        val x = (params["x"] as? Number)?.toFloat()
            ?: return ToolResult.error("invalid_coords", "x must be a number")
        val y = (params["y"] as? Number)?.toFloat()
            ?: return ToolResult.error("invalid_coords", "y must be a number")
        if (x < 0 || y < 0 || x.isNaN() || y.isNaN()) {
            return ToolResult.error("invalid_coords", "x and y must be non-negative numbers")
        }
        val duration = (params["duration_ms"] as? Number)?.toLong()?.coerceIn(100L, 5000L) ?: 800L

        val stroke = GestureDescription.StrokeDescription(tapPath(x, y), 0L, duration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val completed = dispatchAwait(svc, gesture)
        return if (completed) {
            ToolResult.success(mapOf("success" to true, "x" to x, "y" to y, "duration_ms" to duration))
        } else {
            ToolResult.error("gesture_failed", "long_press dispatch was cancelled or rejected")
        }
    }
}
