package io.droidmcp.shell

import android.os.Build
import android.util.Base64
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult

/**
 * `screencap -p [-d <display>]` — captures the screen as a PNG and writes it to
 * stdout. With a privileged shell backend this works without MediaProjection
 * consent (no yellow status-bar indicator, no prompt). Distinct from
 * `screenshot.capture_screen` (MediaProjection) and
 * `accessibility.take_screenshot_via_a11y` (Accessibility-API consent).
 *
 * Routed through [ShellBackend.execBinary] (via [gatedExecBinary]) so the raw
 * PNG bytes survive text-only backends. The result is validated against the
 * 8-byte PNG signature, then base64-encoded; the captured image is always
 * returned as PNG (no re-encoding).
 *
 * Privilege: requires a working [ShellBackend]. Read-only.
 *
 * Params: `display` (optional, default 0 → primary; non-zero adds `-d`). From Android 10 on
 * `screencap -d` takes a physical display id, a long number, so the logical id is looked up in
 * `dumpsys display` first.
 *
 * On success the result map carries `format` (`"png"`), `size_bytes`, and
 * `image_base64`.
 */
class CaptureScreenQuietTool internal constructor(private val shell: ShellBackend, private val sdk: Int) : McpTool {

    constructor(shell: ShellBackend) : this(shell, Build.VERSION.SDK_INT)

    override val name = "capture_screen_quiet"
    override val description = "Take a screenshot through the shell and return it as an image, with no consent prompt or indicator. Needs Shizuku or root."
    override val parameters = listOf(
        ToolParameter("display", "Display id to capture (0 = primary, default).", ParameterType.INTEGER, required = false, minimum = 0.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true)
    override val outputSchema = OutputSchema.obj {
        string("format")
        integer("size_bytes")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val display = (params["display"] as? Number)?.toInt() ?: 0
        if (display < 0) return ToolResult.error("invalid_args", "display must be >= 0")
        val args = buildList {
            add("-p")
            if (display != 0) {
                var id: String? = display.toString()
                if (sdk >= Build.VERSION_CODES.Q) {
                    val lookup = shell.gatedExec("dumpsys", listOf("display")) { result ->
                        id = physicalDisplayId(result.stdout, display)
                        if (id != null) ToolResult.success(emptyMap())
                        else ToolResult.error("invalid_args", "No physical display with id $display. Virtual displays can't be captured.")
                    }
                    if (!lookup.isSuccess) return lookup
                }
                add("-d")
                add(id!!)
            }
        }
        return shell.gatedExecBinary("screencap", args) { result ->
            if (!result.isSuccess) {
                return@gatedExecBinary ToolResult.error("screencap_failed", "exit ${result.exitCode}")
            }
            val bytes = result.stdoutBytes
            if (bytes.size < 16 || !bytes.startsWith(PNG_SIGNATURE)) {
                return@gatedExecBinary ToolResult.error("screencap_failed", "did not return a PNG (${bytes.size} bytes)")
            }
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            ToolResult.success(mapOf(
                "format" to "png",
                "size_bytes" to bytes.size,
                "image_base64" to b64,
            )).withImage("image_base64", "image/png")
        }
    }

    private companion object {
        // 8-byte PNG header
        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )

        private fun ByteArray.startsWith(prefix: ByteArray): Boolean {
            if (size < prefix.size) return false
            for (i in prefix.indices) if (this[i] != prefix[i]) return false
            return true
        }
    }
}

/**
 * Pure: the physical id of logical display [displayId] in the output of `dumpsys display`, whose
 * viewports read `displayId=0, uniqueId='local:4619827259835644672'`. Null for a virtual or
 * unknown display.
 */
internal fun physicalDisplayId(dumpsys: String, displayId: Int): String? =
    Regex("""\bdisplayId=$displayId, uniqueId='local:(\d+)'""").find(dumpsys)?.groupValues?.get(1)
