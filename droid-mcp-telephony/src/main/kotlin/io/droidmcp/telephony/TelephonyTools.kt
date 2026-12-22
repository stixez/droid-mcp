package io.droidmcp.telephony

import android.Manifest
import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper

/**
 * Provider for the telephony tools: phone number, SIM info, network operator, call state, and
 * placing calls ([MakeCallTool]).
 * The declared permissions gate the identity-bearing tools ([GetPhoneNumberTool],
 * [GetSimInfoTool], and call state on API 31+); [GetNetworkOperatorTool] needs none. Each
 * tool degrades gracefully (null fields) when its permission is absent rather than erroring.
 *
 * [MakeCallTool] is registered by [all] only once `CALL_PHONE` is granted, so a host that never asks
 * for it (it isn't in [requiredPermissions]) can't place calls.
 */
object TelephonyTools {

    /** The tools that only read: always registered. */
    fun readTools(context: Context): List<McpTool> = listOf(
        GetPhoneNumberTool(context),
        GetSimInfoTool(context),
        GetNetworkOperatorTool(context),
        GetCallStateTool(context),
    )

    /** [MakeCallTool], whatever is granted; it needs `CALL_PHONE` to work. */
    fun callTools(context: Context): List<McpTool> = listOf(MakeCallTool(context))

    /** Telephony [McpTool]s for the current grant state: [readTools], plus [callTools] with `CALL_PHONE`. */
    fun all(context: Context): List<McpTool> =
        readTools(context) + if (canCall(context)) callTools(context) else emptyList()

    /** True when `CALL_PHONE` is granted. */
    fun canCall(context: Context): Boolean =
        PermissionHelper.hasPermissions(context, listOf(Manifest.permission.CALL_PHONE))

    /** Permissions backing the identity/state tools. */
    fun requiredPermissions(): List<String> = listOf(
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_PHONE_NUMBERS,
    )

    /** True when [requiredPermissions] are granted. */
    fun hasPermissions(context: Context): Boolean =
        PermissionHelper.hasPermissions(context, requiredPermissions())
}
