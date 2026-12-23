package io.droidmcp.sms

import android.Manifest
import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper
import io.droidmcp.core.ResourceProvider

/**
 * Provider for the text-message module: [ReadMessagesTool], [SearchMessagesTool],
 * [ListConversationsTool] and [GetMessageAttachmentTool] read SMS and MMS (`READ_SMS`);
 * [SendMessageTool] and [SendMmsTool] send through `SmsManager` (`SEND_SMS`).
 */
object SmsTools {

    /** Returns all SMS [McpTool]s bound to [context]. */
    fun all(context: Context): List<McpTool> = listOf(
        ReadMessagesTool(context),
        SendMessageTool(context),
        SearchMessagesTool(context),
        ListConversationsTool(context),
        GetMessageAttachmentTool(context),
        SendMmsTool(context),
    )

    /** Permissions this module needs: `READ_SMS` and `SEND_SMS`. */
    fun requiredPermissions(): List<String> = listOf(
        Manifest.permission.READ_SMS,
        Manifest.permission.SEND_SMS,
    )

    /**
     * The newest inbox messages as an MCP resource clients can subscribe to; register with
     * `DroidMcp.Builder.addResourceProvider`. See [SmsResourceProvider].
     */
    fun resources(context: Context): ResourceProvider = SmsResourceProvider(context)

    /**
     * Calls [onChange] on the main thread whenever the SMS store changes (a message arrives, is
     * sent, read or deleted), e.g. to call `DroidMcp.notifyResourceUpdated(SmsResourceProvider.URI)`.
     * Close the result to stop.
     */
    fun observeInbox(context: Context, onChange: () -> Unit): AutoCloseable = SmsObserver(context.applicationContext, onChange)

    internal fun hasReadPermission(context: Context): Boolean =
        PermissionHelper.hasPermissions(context, listOf(Manifest.permission.READ_SMS))

    /** True if all [requiredPermissions] are currently granted. */
    fun hasPermissions(context: Context): Boolean =
        PermissionHelper.hasPermissions(context, requiredPermissions())
}
