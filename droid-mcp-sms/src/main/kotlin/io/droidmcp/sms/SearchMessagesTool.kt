package io.droidmcp.sms

import android.content.Context
import io.droidmcp.core.*
import io.droidmcp.core.support.SqlLike

/**
 * Searches the text of all SMS and MMS (across boxes) for `query` (SQL `LIKE` substring; `%`, `_`
 * and `\` in `query` match literally), newest first. Requires `READ_SMS`. Output: `messages` (see
 * [messageFields]), `count`, and the echoed `query`, capped at `limit` (1–100, default 10).
 */
class SearchMessagesTool(private val context: Context) : McpTool {

    override val name = "search_messages"
    override val description = "Find text messages (SMS and MMS) whose text contains a keyword."
    override val parameters = listOf(
        ToolParameter("query", "Search keyword", ParameterType.STRING, required = true),
        ToolParameter("limit", "Max results. Default 10.", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("messages") { messageFields() }
        integer("count")
        string("query")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val query = params["query"]?.toString()
            ?: return ToolResult.error("query is required")
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 10

        val pattern = "%${SqlLike.escape(query)}%"
        val store = MessageStore(context)
        val messages = MessageStore.newest(store.searchSms(pattern, limit), store.searchMms(pattern, limit), limit)
        return ToolResult.success(mapOf(
            "messages" to messages.map(MessageStore::toMap),
            "count" to messages.size,
            "query" to query,
        ))
    }
}
