package io.droidmcp.apps

import android.content.Context
import android.content.pm.ApplicationInfo
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult

/**
 * Lists installed applications, sorted by display label, optionally including system apps
 * (`include_system` param, default false). No permissions; the module's manifest declares a
 * `<queries>` element for `MAIN`/`LAUNCHER` intents so API 30+ package-visibility filtering
 * doesn't reduce this to a handful of force-visible packages — apps with no launcher activity
 * (background-only) are still excluded by design.
 * Output: `apps` (each `{app_name, package_name, version, is_system_app}`) capped at the
 * `limit` param, plus `count`, `include_system`, `total` (matches before the limit) and `truncated`.
 * `query` keeps only apps whose name or package contains it, ignoring case.
 */
class ListInstalledAppsTool(private val context: Context) : McpTool {

    override val name = "list_installed_apps"
    override val description = "List installed apps with their names, package names and versions, optionally only those matching a query. Use it to find the package name for launch_app or get_app_info."
    override val parameters = listOf(
        ToolParameter("query", "Only apps whose name or package name contains this text", ParameterType.STRING),
        ToolParameter("include_system", "Include system apps in results (default: false)", ParameterType.BOOLEAN),
        ToolParameter("limit", "Maximum number of apps to return (1-100, default: 50)", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("apps") {
            string("app_name")
            string("package_name")
            string("version")
            boolean("is_system_app")
        }
        integer("count")
        boolean("include_system")
        integer("total", "Matching apps, before limit")
        boolean("truncated", "True when limit cut the list; narrow it with query")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val includeSystem = params["include_system"] as? Boolean ?: false
        val query = params["query"]?.toString()?.trim().orEmpty()
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 50

        val pm = context.packageManager
        // Labels are loaded once per app (each loadLabel is a resource lookup) and reused for
        // both the sort key and the output. Flags 0: no metadata is read.
        val matches = pm.getInstalledApplications(0)
            .filter { app -> includeSystem || (app.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { app -> app to app.loadLabel(pm).toString() }
            .filter { (app, label) -> label.contains(query, ignoreCase = true) || app.packageName.contains(query, ignoreCase = true) }
            .sortedBy { (_, label) -> label.lowercase() }
        val apps = matches.take(limit)
            .map { (app, label) ->
                val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                val versionName = try {
                    pm.getPackageInfo(app.packageName, 0).versionName ?: ""
                } catch (e: Exception) {
                    ""
                }
                mapOf(
                    "app_name" to label,
                    "package_name" to app.packageName,
                    "version" to versionName,
                    "is_system_app" to isSystem,
                )
            }

        return ToolResult.success(mapOf(
            "apps" to apps,
            "count" to apps.size,
            "include_system" to includeSystem,
            "total" to matches.size,
            "truncated" to (matches.size > apps.size),
        ))
    }
}
