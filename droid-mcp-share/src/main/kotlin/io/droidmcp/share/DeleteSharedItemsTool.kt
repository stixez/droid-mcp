package io.droidmcp.share

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult

/** Deletes items from the [SharedInbox]. The user's originals aren't touched. Output: `deleted`, `remaining`. */
class DeleteSharedItemsTool internal constructor(private val inbox: () -> SharedInbox) : McpTool {

    constructor(context: Context) : this({ SharedInbox(context) })

    override val name = "delete_shared_items"
    override val description = "Delete things the user shared from the list that list_shared_items shows, once they are no longer needed. Only this app's copies go; the originals on the phone stay."
    override val parameters = listOf(
        ToolParameter("ids", "Ids from list_shared_items", ParameterType.ARRAY, required = true, itemsType = ParameterType.STRING),
    )
    override val annotations = ToolAnnotations(destructiveHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        integer("deleted")
        integer("remaining")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val ids = (params["ids"] as? List<*>)?.mapNotNull { it?.toString() }?.toSet()
        if (ids.isNullOrEmpty()) return ToolResult.error("ids is required: a list of ids from list_shared_items")
        val box = inbox()
        val deleted = box.delete(ids)
        if (deleted == 0) return ToolResult.error("Nothing shared has these ids; list_shared_items shows what is there")
        return ToolResult.success(mapOf("deleted" to deleted, "remaining" to box.list().size))
    }
}
