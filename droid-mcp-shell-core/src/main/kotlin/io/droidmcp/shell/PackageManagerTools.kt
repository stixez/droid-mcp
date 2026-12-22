package io.droidmcp.shell

import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * `pm install [-r] <path>` — silently install an APK from a local file path,
 * with no user prompt. The path must be absolute, end in `.apk`, and contain no
 * `..` segments (so it can't be mistaken for a `pm` option); beyond that the
 * host is trusted to vet it — there is no storage sandbox here (the
 * [ShellBackend] is the privilege boundary), and ANY readable APK can be
 * installed, including ones that request dangerous permissions. Success is
 * detected by `"Success"` in stdout.
 *
 * The package installer (`system_server`) may not read shared storage, so an APK outside
 * [STAGING_DIR] is copied there first and the copy is deleted afterwards.
 *
 * Privilege: requires a working [ShellBackend] (Shizuku shell-UID or root).
 *
 * Params: `path` (required, absolute apk path), `replace` (optional, default
 * `true` → adds `-r`).
 *
 * On success the result map carries `success` (true) and `path`.
 */
class InstallApkTool(private val shell: ShellBackend) : McpTool {
    override val name = "install_apk"
    override val description = "Install an APK file without prompting the user. Needs Shizuku or root."
    override val parameters = listOf(
        ToolParameter("path", "Absolute path to the .apk file on the device.", ParameterType.STRING, required = true),
        ToolParameter("replace", "Replace an existing install (default true). Maps to `pm install -r`.", ParameterType.BOOLEAN, required = false),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("path")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val path = params["path"]?.toString()?.takeIf { it.isNotBlank() }
            ?: return ToolResult.error("invalid_args", "path is required")
        validateApkPath(path)?.let { return ToolResult.error("invalid_args", it) }
        val replace = (params["replace"] as? Boolean) ?: true
        if (path.startsWith(STAGING_DIR)) return install(path, reportedPath = path, replace)

        val copy = "${STAGING_DIR}droid-mcp-${UUID.randomUUID()}.apk"
        try {
            val copied = shell.gatedExec("cp", listOf(path, copy)) { result ->
                if (result.isSuccess) ToolResult.success(emptyMap())
                else ToolResult.error("install_failed", "Can't read $path: ${firstLine(result)}")
            }
            return if (copied.isSuccess) install(copy, reportedPath = path, replace) else copied
        } finally {
            // Also after a cancelled call or a failed copy: an APK can be hundreds of MB.
            withContext(NonCancellable) { runCatching { shell.exec("rm", listOf("-f", copy)) } }
        }
    }

    private suspend fun install(apk: String, reportedPath: String, replace: Boolean): ToolResult {
        val args = buildList {
            add("install")
            if (replace) add("-r")
            add(apk)
        }
        return shell.gatedExec("pm", args) { result ->
            if (result.isSuccess && result.stdout.contains("Success", ignoreCase = true)) {
                ToolResult.success(mapOf("success" to true, "path" to reportedPath))
            } else {
                ToolResult.error("install_failed", firstLine(result))
            }
        }
    }

    private fun firstLine(result: ShellResult): String =
        result.output.lineSequence().firstOrNull()?.take(200)?.ifBlank { null } ?: "unknown"

    /**
     * Returns a rejection reason, or `null` if [path] is acceptable. The path is
     * handed to `pm` as a discrete argv entry, so this isn't about shell injection —
     * it stops a value like `-g` or `--user 10` from being parsed as a `pm install`
     * option, and keeps the tool to what it advertises (a single local `.apk` file).
     */
    private fun validateApkPath(path: String): String? = when {
        !path.startsWith("/") -> "path must be absolute (start with '/')"
        !path.endsWith(".apk", ignoreCase = true) -> "path must end in .apk"
        path.any { it == '\u0000' || it == '\n' || it == '\r' } -> "path contains control characters"
        path.split('/').any { it == ".." } -> "path must not contain '..' segments"
        else -> null
    }

    private companion object {
        /** Readable by the package installer and writable by the shell. */
        private const val STAGING_DIR = "/data/local/tmp/"
    }
}

/**
 * `pm uninstall [-k] <pkg>` — silently uninstall an app by package name, no
 * user prompt. Success is detected by `"Success"` in stdout.
 *
 * Privilege: requires a working [ShellBackend].
 *
 * Params: `package_name` (required), `keep_data` (optional, default `false` →
 * adds `-k` to retain the app's data/cache directories).
 *
 * On success the result map carries `success` (true) and `package_name`.
 */
class UninstallAppTool(private val shell: ShellBackend) : McpTool {
    override val name = "uninstall_app"
    override val description = "Uninstall an app by package name without prompting, optionally keeping its data. Needs Shizuku or root."
    override val parameters = listOf(
        ToolParameter("package_name", "Application package name (e.g. 'com.example.app').", ParameterType.STRING, required = true),
        ToolParameter("keep_data", "Keep application data on uninstall (`pm uninstall -k`, default false).", ParameterType.BOOLEAN, required = false),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("package_name")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val pkg = ShellValidation.requirePackageName(params["package_name"]?.toString())
            .getOrElse { return (it as ShellValidationFailure).let { f -> ToolResult.error(f.code, f.detail) } }
        val keepData = (params["keep_data"] as? Boolean) ?: false
        val args = buildList {
            add("uninstall")
            if (keepData) add("-k")
            add(pkg)
        }
        return shell.gatedExec("pm", args) { result ->
            if (result.isSuccess && result.stdout.contains("Success", ignoreCase = true)) {
                ToolResult.success(mapOf("success" to true, "package_name" to pkg))
            } else {
                ToolResult.error("uninstall_failed", result.output.lineSequence().firstOrNull()?.take(200) ?: "unknown")
            }
        }
    }
}

/**
 * `pm clear <pkg>` — wipe an app's data and cache directories (equivalent to
 * Settings > Apps > Storage > Clear data). Success is detected by `"Success"`
 * in stdout.
 *
 * Privilege: requires a working [ShellBackend].
 *
 * Params: `package_name` (required).
 *
 * On success the result map carries `success` (true) and `package_name`.
 */
class ClearAppDataTool(private val shell: ShellBackend) : McpTool {
    override val name = "clear_app_data"
    override val description = "Wipe an app's data and cache via `pm clear`. Equivalent to Settings > Apps > Storage > Clear data."
    override val parameters = listOf(
        ToolParameter("package_name", "Application package name.", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("package_name")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val pkg = ShellValidation.requirePackageName(params["package_name"]?.toString())
            .getOrElse { return (it as ShellValidationFailure).let { f -> ToolResult.error(f.code, f.detail) } }
        return shell.gatedExec("pm", listOf("clear", pkg)) { result ->
            if (result.isSuccess && result.stdout.contains("Success", ignoreCase = true)) {
                ToolResult.success(mapOf("success" to true, "package_name" to pkg))
            } else {
                ToolResult.error("clear_failed", result.output.lineSequence().firstOrNull()?.take(200) ?: "unknown")
            }
        }
    }
}

/**
 * `am force-stop <pkg>` — terminate all of an app's processes (equivalent to
 * Settings > Apps > Force stop). The command is silent on success, so this
 * tool trusts the exit code rather than scanning stdout.
 *
 * Privilege: requires a working [ShellBackend].
 *
 * Params: `package_name` (required).
 *
 * On success the result map carries `success` (true) and `package_name`.
 */
class ForceStopAppTool(private val shell: ShellBackend) : McpTool {
    override val name = "force_stop_app"
    override val description = "Force-stop an app via `am force-stop`. Terminates all of its processes. Equivalent to Settings > Apps > Force stop."
    override val parameters = listOf(
        ToolParameter("package_name", "Application package name.", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("package_name")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val pkg = ShellValidation.requirePackageName(params["package_name"]?.toString())
            .getOrElse { return (it as ShellValidationFailure).let { f -> ToolResult.error(f.code, f.detail) } }
        return shell.gatedExec("am", listOf("force-stop", pkg)) { result ->
            // am force-stop is silent on success — no "Success" in stdout. Trust the exit code.
            if (result.isSuccess) {
                ToolResult.success(mapOf("success" to true, "package_name" to pkg))
            } else {
                ToolResult.error("force_stop_failed", result.stderr.lineSequence().firstOrNull()?.take(200) ?: "exit ${result.exitCode}")
            }
        }
    }
}

/**
 * `pm disable-user --user 0 <pkg>` — disable a system or user app for the
 * primary user without uninstalling it (hides it from the launcher, stops
 * background activity). Reversible via [EnableAppTool]. Idempotent. Success is
 * detected by `"disabled-user"` in stdout.
 *
 * Privilege: requires a working [ShellBackend].
 *
 * Params: `package_name` (required).
 *
 * On success the result map carries `success` (true), `package_name`, and
 * `state` (`"disabled"`).
 */
class DisableAppTool(private val shell: ShellBackend) : McpTool {
    override val name = "disable_app"
    override val description = "Disable an app for the primary user via `pm disable-user --user 0`. Hides it from the launcher and prevents background activity without uninstalling. Reversible via `enable_app`. Idempotent — disabling an already-disabled app returns success with the same final state."
    override val parameters = listOf(
        ToolParameter("package_name", "Application package name.", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(destructiveHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("package_name")
        string("state", "enabled or disabled")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val pkg = ShellValidation.requirePackageName(params["package_name"]?.toString())
            .getOrElse { return (it as ShellValidationFailure).let { f -> ToolResult.error(f.code, f.detail) } }
        return shell.gatedExec("pm", listOf("disable-user", "--user", "0", pkg)) { result ->
            if (result.isSuccess && result.stdout.contains("disabled-user", ignoreCase = true)) {
                ToolResult.success(mapOf("success" to true, "package_name" to pkg, "state" to "disabled"))
            } else {
                ToolResult.error("disable_failed", result.output.lineSequence().firstOrNull()?.take(200) ?: "unknown")
            }
        }
    }
}

/**
 * `pm enable <pkg>` — re-enable a previously disabled app (the inverse of
 * [DisableAppTool]). Idempotent. Success is detected by `"enabled"` in stdout.
 *
 * Privilege: requires a working [ShellBackend].
 *
 * Params: `package_name` (required).
 *
 * On success the result map carries `success` (true), `package_name`, and
 * `state` (`"enabled"`).
 */
class EnableAppTool(private val shell: ShellBackend) : McpTool {
    override val name = "enable_app"
    override val description = "Re-enable a previously disabled app via `pm enable`. Idempotent — enabling an already-enabled app is a no-op."
    override val parameters = listOf(
        ToolParameter("package_name", "Application package name.", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(destructiveHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        string("package_name")
        string("state", "enabled or disabled")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val pkg = ShellValidation.requirePackageName(params["package_name"]?.toString())
            .getOrElse { return (it as ShellValidationFailure).let { f -> ToolResult.error(f.code, f.detail) } }
        return shell.gatedExec("pm", listOf("enable", pkg)) { result ->
            if (result.isSuccess && result.stdout.contains("enabled", ignoreCase = true)) {
                ToolResult.success(mapOf("success" to true, "package_name" to pkg, "state" to "enabled"))
            } else {
                ToolResult.error("enable_failed", result.output.lineSequence().firstOrNull()?.take(200) ?: "unknown")
            }
        }
    }
}
