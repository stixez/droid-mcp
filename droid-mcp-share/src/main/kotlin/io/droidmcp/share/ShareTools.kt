package io.droidmcp.share

import android.content.Context
import io.droidmcp.core.McpTool

/**
 * Provider for the tools that hand a client what the user shared to the app from other apps
 * ([ListSharedItemsTool], [GetSharedItemTool], [DeleteSharedItemsTool]). The app needs an activity
 * that receives shares and passes them to [ShareReceiver]; the droid-mcp app's `ShareActivity` is one.
 */
object ShareTools {

    /** All share tools, bound to [context]. */
    fun all(context: Context): List<McpTool> = listOf(
        ListSharedItemsTool(context),
        GetSharedItemTool(context),
        DeleteSharedItemsTool(context),
    )

    /** None: the user hands over each item, so nothing has to be allowed first. */
    fun requiredPermissions(): List<String> = emptyList()

    /** Always true. */
    fun hasPermissions(@Suppress("UNUSED_PARAMETER") context: Context): Boolean = true
}
