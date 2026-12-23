package io.droidmcp.sms

import android.content.Context
import io.droidmcp.core.*
import io.droidmcp.core.support.StrictDates

/**
 * Reads text messages, SMS and MMS together, newest first: from the inbox or sent box, or one
 * conversation. `address` matches a raw case-insensitive substring, a digits-only substring after
 * normalizing formatting (`+1 (555) 010-9999` → `+15550109999`), or `PhoneNumberUtils.compare`
 * (tolerates national vs international prefixes); see [SmsUtils.addressMatches]. In a group it
 * matches who sent the message, not everyone in the group. `since` is a strict `yyyy-MM-dd`; an
 * unparseable value is an error. Requires `READ_SMS`. Output: `messages` (see [messageFields]),
 * `count`, and the resolved `box`. `box` is 'inbox' (default), 'sent' or 'all' (default with
 * `thread_id`); `limit` clamps to 1–100 (default 10).
 */
class ReadMessagesTool(private val context: Context) : McpTool {

    override val name = "read_messages"
    override val description = "Read recent text messages (SMS, and MMS with pictures and groups), newest first, optionally from one phone number, one conversation or since a date. For a whole conversation, get its thread_id from list_conversations."
    override val parameters = listOf(
        ToolParameter("box", "Message box: 'inbox', 'sent' or 'all'. Default 'inbox', or 'all' with thread_id.", ParameterType.STRING, enumValues = listOf("inbox", "sent", "all")),
        ToolParameter("address", "Filter by phone number", ParameterType.STRING),
        ToolParameter("thread_id", "Only this conversation, from list_conversations", ParameterType.INTEGER),
        ToolParameter("since", "Only messages after this date (YYYY-MM-DD)", ParameterType.STRING),
        ToolParameter("limit", "Max results. Default 10.", ParameterType.INTEGER, minimum = 1.0, maximum = 100.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("messages") { messageFields() }
        integer("count")
        string("box")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val threadId = params["thread_id"]?.let {
            (it as? Number)?.toLong() ?: return ToolResult.error("thread_id must be a number")
        }
        val box = params["box"]?.toString()?.trim()?.lowercase() ?: if (threadId != null) "all" else "inbox"
        if (box !in setOf("inbox", "sent", "all")) {
            return ToolResult.error("Invalid box '$box'. Use: inbox, sent, all")
        }
        val address = params["address"]?.toString()?.takeIf { it.isNotBlank() }
        val sinceMillis = params["since"]?.toString()?.let {
            StrictDates.parse("yyyy-MM-dd", it)?.time
                ?: return ToolResult.error("Invalid since date '$it'. Use format: YYYY-MM-DD")
        }
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 100) ?: 10

        val messages = MessageStore(context).messages(box, limit, address, sinceMillis, threadId)
        return ToolResult.success(mapOf(
            "messages" to messages.map(MessageStore::toMap),
            "count" to messages.size,
            "box" to box,
        ))
    }
}
