package io.droidmcp.share

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.canCallTool
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lists what is in the [SharedInbox], newest first. Output: `items` (each `{id, kind, name,
 * content_type, size_bytes, shared_at, preview?}`), `count` and `total`.
 */
class ListSharedItemsTool internal constructor(private val inbox: () -> SharedInbox) : McpTool {

    constructor(context: Context) : this({ SharedInbox(context) })

    override val name = "list_shared_items"
    override val description = "List what the user sent here with the Share button in other apps on the phone (photos, documents, links, text), newest first. Use it when they say they shared something; get_shared_item fetches one."
    override val parameters = listOf(
        ToolParameter("limit", "Maximum number of items to return (1-100, default: 20)", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("items") {
            string("id", "For get_shared_item")
            string("kind", "text (a link or a note) or file")
            string("name", "File name, or the title that came with a text", nullable = true)
            string("content_type")
            integer("size_bytes")
            string("shared_at")
            string("preview", "The start of a text", optional = true)
        }
        integer("count")
        integer("total", "How many are waiting altogether")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 20
        val dates = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        // The contents are for whoever may fetch them.
        val withPreview = canCallTool("get_shared_item")
        val all = inbox().list()
        val items = all.take(limit).map { item ->
            buildMap {
                put("id", item.id)
                put("kind", item.kind.name.lowercase(Locale.US))
                put("name", item.name)
                put("content_type", item.mimeType)
                put("size_bytes", item.sizeBytes)
                put("shared_at", dates.format(Date(item.sharedAt)))
                if (withPreview) item.preview?.let { put("preview", it) }
            }
        }
        return ToolResult.success(mapOf("items" to items, "count" to items.size, "total" to all.size))
    }
}
