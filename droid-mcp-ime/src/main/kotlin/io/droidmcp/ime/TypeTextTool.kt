package io.droidmcp.ime

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.support.ScreenChangeSupport

/**
 * Inserts text at the cursor via `InputConnection.commitText`. Requires the droid-mcp IME to
 * be active with an editor focused, else [imeNotActiveError]. Output on success: `success`
 * (true) and the inserted `length`; a `false` return from `commitText` (e.g. the connection
 * was invalidated mid-call) surfaces as an error.
 */
class TypeTextTool(private val context: Context) : McpTool {

    override val name = "type_text"
    override val description = "Type text into the focused text field at the cursor. Needs the droid-mcp keyboard to be active (is_ime_active)."
    override val parameters = listOf(
        ToolParameter("text", "Text to insert at the cursor.", ParameterType.STRING, required = true),
        ScreenChangeSupport.PARAMETER,
    )
    override val annotations = ToolAnnotations(destructiveHint = true)
    override val outputSchema = OutputSchema.obj {
        boolean("success")
        integer("length")
        ScreenChangeSupport.field(this)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult = ScreenChangeSupport.around(params) { act(params) }

    private fun act(params: Map<String, Any>): ToolResult {
        val ic = InputMethodServiceHolder.service?.connection()
            ?: return ToolResult.error(imeNotActiveError())
        val text = params["text"]?.toString()
            ?: return ToolResult.error("text is required")
        val ok = ic.commitText(text, 1)
        return if (ok) {
            ToolResult.success(mapOf("success" to true, "length" to text.length))
        } else {
            ToolResult.error("commitText returned false; the InputConnection may have been invalidated.")
        }
    }
}
