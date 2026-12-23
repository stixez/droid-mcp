package io.droidmcp.sms

import android.content.Context
import io.droidmcp.core.*

/**
 * Lists text-message conversations, the most recently used first, with who is in them and their
 * last message. Requires `READ_SMS`. `address` keeps those a phone number takes part in; `limit`
 * clamps to 1–50 (default 10). Output: `conversations` ({thread_id, participants, is_group, unread,
 * last_message?}) and `count`.
 */
class ListConversationsTool(private val context: Context) : McpTool {

    override val name = "list_conversations"
    override val description = "List text-message conversations, newest first: the phone numbers in each, whether it's a group, how many messages are unread, and the last message. Read one with read_messages and its thread_id."
    override val parameters = listOf(
        ToolParameter("address", "Only conversations with this phone number", ParameterType.STRING),
        ToolParameter("limit", "Max results. Default 10.", ParameterType.INTEGER, minimum = 1.0, maximum = 50.0),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        array("conversations") {
            integer("thread_id")
            arrayOf("participants", OutputSchema.string(), "Phone numbers or senders, without this phone")
            boolean("is_group")
            integer("unread")
            obj("last_message", optional = true) { messageFields() }
        }
        integer("count")
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        // The last messages are what read_messages guards.
        if (!canCallTool("read_messages")) return ToolResult.error("tool_not_allowed", "list_conversations needs read_messages, which is off for this client")
        val address = params["address"]?.toString()?.takeIf { it.isNotBlank() }
        val limit = (params["limit"] as? Number)?.toInt()?.coerceIn(1, 50) ?: 10
        val store = MessageStore(context)
        val unread = store.unreadByThread()
        val conversations = store.mms.threads(limit) { t ->
            address == null || t.participants.any { SmsUtils.addressMatches(it, address) }
        }.map { thread ->
            buildMap<String, Any?> {
                put("thread_id", thread.id)
                put("participants", thread.participants)
                put("is_group", thread.participants.size > 1)
                put("unread", unread[thread.id] ?: 0)
                store.messages("all", 1, threadId = thread.id).firstOrNull()?.let { put("last_message", MessageStore.toMap(it)) }
            }
        }
        return ToolResult.success(mapOf("conversations" to conversations, "count" to conversations.size))
    }
}
