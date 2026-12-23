package io.droidmcp.core.support

import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool

/**
 * `return_changes` for tools that act on the screen: they wait for it to settle and return what the
 * action changed, so a model needn't call `query_screen` after every step. Reading the screen takes
 * the accessibility module; it sets [observer] while its service runs, so the keyboard module can
 * offer the same without depending on it.
 */
object ScreenChangeSupport {

    const val MAX_ELEMENTS = 200

    /** Add it to the tool's parameters. */
    val PARAMETER = ToolParameter(
        "return_changes",
        "Also wait for the screen to settle and return what changed on it, in `screen`. Saves calling query_screen next. Default false.",
        ParameterType.BOOLEAN,
    )

    /** Runs an action and adds `screen` to its result when it succeeds. */
    fun interface Observer {
        suspend fun observe(act: suspend () -> ToolResult): ToolResult
    }

    /** Reads the screen for tools of other modules; null while the accessibility service is off. */
    @Volatile
    var observer: Observer? = null

    /** The `screen` field, for the tool's output schema. */
    fun field(schema: OutputSchema.ObjectBuilder) = schema.obj("screen", "What changed on screen; only with return_changes", optional = true) {
        boolean("changed")
        boolean("settled", "False if the screen was still changing after 3 s")
        string("package_name", "The app in front now", nullable = true)
        boolean("new_window", "Another window is in front: `elements` is the whole screen, not only what changed")
        array("elements", "New, changed or moved elements, top to bottom") {
            string("text", "Text, or null for password fields", nullable = true)
            string("description", nullable = true, optional = true)
            string("view_id", nullable = true, optional = true)
            string("class", "Class name without its package", nullable = true)
            arrayOf("center", OutputSchema.integer(), "[x, y] to tap")
            arrayOf("can", OutputSchema.string(), "click, long_click, scroll, edit", optional = true)
            arrayOf("state", OutputSchema.string(), "checked, selected, focused, disabled, password", optional = true)
        }
        boolean("truncated", "More than $MAX_ELEMENTS elements changed")
        arrayOf("gone", OutputSchema.string(), "Texts no longer on screen")
    }

    /**
     * Runs [act], through [observer] when [params] ask for the changes. Screen contents are what
     * `query_screen` guards, so a client that may not call it is refused before anything is done.
     */
    suspend fun around(params: Map<String, Any>, observer: Observer? = this.observer, act: suspend () -> ToolResult): ToolResult {
        if (params[PARAMETER.name] as? Boolean != true) return act()
        if (!canCallTool("query_screen")) {
            return ToolResult.error("tool_not_allowed", "return_changes needs query_screen, which is off for this client. Nothing was done; call again without return_changes.")
        }
        observer ?: return ToolResult.error("accessibility_not_enabled", "return_changes needs the accessibility service, which is off. Nothing was done; call again without return_changes.")
        return observer.observe(act)
    }
}
