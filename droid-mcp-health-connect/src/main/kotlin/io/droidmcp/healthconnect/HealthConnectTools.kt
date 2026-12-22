package io.droidmcp.healthconnect

import android.content.Context
import android.os.Build
import io.droidmcp.core.McpTool
import io.droidmcp.core.PermissionHelper

/**
 * Provider for the Health Connect tools: [GetHealthSummaryTool] and [ReadHealthRecordsTool]. They
 * read what other apps and watches saved in Health Connect; nothing is written.
 *
 * Needs Android 14, where Health Connect is part of the system ([isSupported]). Opt-in: not in
 * `droid-mcp-all`, so apps that don't use it don't declare health permissions. The host app must
 * declare an activity that explains why it reads health data, or Android refuses the request.
 */
object HealthConnectTools {

    /** Both Health Connect [McpTool]s; below Android 14 they return an error. */
    fun all(context: Context): List<McpTool> = listOf(
        GetHealthSummaryTool(context),
        ReadHealthRecordsTool(context),
    )

    /** True on Android 14 and later. */
    fun isSupported(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** One permission per kind of data; empty where Health Connect isn't supported. */
    fun requiredPermissions(): List<String> =
        if (isSupported()) HealthPermission.entries.map { it.permission } else emptyList()

    /**
     * Worth asking for together with [requiredPermissions]: reading while the app isn't open (a server
     * in the background needs it), and data from more than 30 days before access was granted.
     */
    fun optionalPermissions(): List<String> =
        if (isSupported()) listOf(READ_IN_BACKGROUND, READ_HISTORY) else emptyList()

    /**
     * True when at least one of [requiredPermissions] is granted. The user picks the kinds of data one
     * by one, and each tool works with what it gets.
     */
    fun hasPermissions(context: Context): Boolean =
        isSupported() && HealthPermission.entries.any { it.isGranted(context) }

    /** True when every kind of data, background reads and older data are allowed. */
    fun hasAllPermissions(context: Context): Boolean =
        isSupported() && PermissionHelper.hasPermissions(context, requiredPermissions() + optionalPermissions())

    internal fun mayReadHistory(context: Context): Boolean = PermissionHelper.hasPermissions(context, listOf(READ_HISTORY))

    internal const val READ_IN_BACKGROUND = "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
    internal const val READ_HISTORY = "android.permission.health.READ_HEALTH_DATA_HISTORY"
}

/** The kinds of data the tools read. [key] names it in results. */
internal enum class HealthPermission(val key: String, val permission: String) {
    Steps("steps", "android.permission.health.READ_STEPS"),
    Distance("distance", "android.permission.health.READ_DISTANCE"),
    Sleep("sleep", "android.permission.health.READ_SLEEP"),
    HeartRate("heart_rate", "android.permission.health.READ_HEART_RATE"),
    Exercise("exercise", "android.permission.health.READ_EXERCISE"),
    Weight("weight", "android.permission.health.READ_WEIGHT"),
    ;

    fun isGranted(context: Context): Boolean = PermissionHelper.hasPermissions(context, listOf(permission))
}
