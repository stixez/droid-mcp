package io.droidmcp.sms

import android.Manifest
import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper
import io.droidmcp.core.ResourceProvider

/**
 * Provider for the SMS tool module. Wires up [ReadMessagesTool], [SendMessageTool], and
 * [SearchMessagesTool]. Reads query `Telephony.Sms` (needs `READ_SMS`); sending uses
 * `SmsManager` (needs `SEND_SMS`).
 */
object SmsTools {

    /** Returns all SMS [McpTool]s bound to [context]. */
    fun all(context: Context): List<McpTool> = listOf(
        ReadMessagesTool(context),
        SendMessageTool(context),
        SearchMessagesTool(context),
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
