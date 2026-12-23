package io.droidmcp.sms

import android.content.Context
import android.graphics.Bitmap
import io.droidmcp.core.*
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Returns a picture from an MMS as an image, scaled to at most [MAX_SIDE] pixels a side, or the
 * contents of a text attachment such as a contact card (up to 64 KB). Requires `READ_SMS`.
 * Output: `content_type`, `name`, then `width`, `height` and `image_base64` for a picture (over MCP
 * the image travels as an image block) or `text`.
 */
class GetMessageAttachmentTool(private val context: Context) : McpTool {

    override val name = "get_message_attachment"
    override val description = "Show a picture from an MMS message, or the text of an attached contact card or note. Takes the attachment_id that read_messages returns. Videos and sound aren't supported."
    override val parameters = listOf(
        ToolParameter("attachment_id", "From `attachments` in read_messages, search_messages or list_conversations", ParameterType.INTEGER, required = true),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true, idempotentHint = true)
    override val outputSchema = OutputSchema.obj {
        string("content_type")
        string("name", nullable = true)
        integer("width", optional = true)
        integer("height", optional = true)
        string("text", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val id = (params["attachment_id"] as? Number)?.toLong() ?: return ToolResult.error("attachment_id is required")
        // Attachments are part of the messages: whoever may not read those doesn't get these.
        if (!canCallTool("read_messages")) return ToolResult.error("tool_not_allowed", "get_message_attachment needs read_messages, which is off for this client")
        val store = MmsStore(context.contentResolver)
        val (type, name) = store.part(id) ?: return ToolResult.error("No attachment with id $id")
        val base = mapOf<String, Any?>("content_type" to type, "name" to name)
        return when {
            type.startsWith("image/") -> {
                val bitmap = Pictures.decode(MAX_SIDE) { store.openPart(id) } ?: return ToolResult.error("Couldn't read this picture ($type)")
                val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
                ToolResult.success(base + mapOf(
                    "width" to bitmap.width,
                    "height" to bitmap.height,
                    "image_base64" to Base64.getEncoder().encodeToString(jpeg),
                )).withImage("image_base64", "image/jpeg")
            }
            type.startsWith("text/") -> {
                val text = store.openPart(id)?.use { MmsStore.readUpTo(it, MmsStore.MAX_TEXT_BYTES).toString(Charsets.UTF_8) }
                    ?: return ToolResult.error("Couldn't read this attachment")
                ToolResult.success(base + ("text" to text))
            }
            else -> ToolResult.error("Only pictures and text can be shown, and this is $type. Open the message on the phone to see it.")
        }
    }

    private companion object {
        const val MAX_SIDE = 1280
    }
}
