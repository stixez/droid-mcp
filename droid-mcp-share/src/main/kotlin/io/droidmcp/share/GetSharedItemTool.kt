package io.droidmcp.share

import android.content.Context
import android.graphics.Bitmap
import io.droidmcp.core.FileDownload
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.offerTransfer
import io.droidmcp.core.support.CurlCommands
import io.droidmcp.core.support.PictureSupport
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * Returns one item of the [SharedInbox]: the `text` of a link, note or text file (the first
 * [MAX_TEXT] characters), a picture scaled to at most [MAX_SIDE] pixels a side as an image, and for
 * files a temporary address (see [offerTransfer]) with the original. In-process, where there is no
 * address to give, `path` says where the app keeps the file.
 */
class GetSharedItemTool internal constructor(private val inbox: () -> SharedInbox) : McpTool {

    constructor(context: Context) : this({ SharedInbox(context) })

    override val name = "get_shared_item"
    override val description = "Get one thing the user shared from the phone, by its id from list_shared_items: the text or link itself, a picture to look at, and for any file a temporary URL to download the original. Fetch it with GET and the same Authorization header this MCP connection uses; `command` does that with curl if the environment variable DROID_MCP_TOKEN holds the token."
    override val parameters = listOf(
        ToolParameter("id", "From list_shared_items", ParameterType.STRING, required = true),
    )
    override val annotations = ToolAnnotations(readOnlyHint = true)
    override val outputSchema = OutputSchema.obj {
        string("id")
        string("name", nullable = true)
        string("content_type")
        integer("size_bytes")
        string("text", "For a link, a note or a text file", optional = true)
        boolean("text_truncated", "The text is longer than this", optional = true)
        integer("width", "Of the picture as shown, not of the original", optional = true)
        integer("height", optional = true)
        string("url", "For a file: where to download the original", optional = true)
        integer("expires_in_seconds", optional = true)
        string("command", "curl command for a POSIX shell; expects the token in the DROID_MCP_TOKEN environment variable", optional = true)
        string("path", "Where the app keeps the file; only without a url", optional = true)
    }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val id = params["id"]?.toString() ?: return ToolResult.error("id is required")
        val box = inbox()
        val item = box.find(id) ?: return ToolResult.error("Nothing shared has the id $id. Items are deleted after ${SharedInbox.KEEP_DAYS} days; list_shared_items shows what is there.")
        val file = box.content(item)
        val data = mutableMapOf<String, Any?>(
            "id" to item.id,
            "name" to item.name,
            "content_type" to item.mimeType,
            "size_bytes" to item.sizeBytes,
        )
        var text: Pair<String, Boolean>? = null
        if (item.kind == SharedItem.Kind.Text || isText(item.mimeType)) text = readText(file)
        text?.let { (start, truncated) ->
            data["text"] = start
            data["text_truncated"] = truncated
        }
        // A long text is offered whole as a file too.
        if (item.kind == SharedItem.Kind.File || text?.second == true) data += address(item, file, box)
        val picture = if (item.mimeType.startsWith("image/")) PictureSupport.decode(MAX_SIDE) { file.inputStream() } else null
        picture ?: return ToolResult.success(data)
        data["width"] = picture.width
        data["height"] = picture.height
        val jpeg = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        data["image_base64"] = Base64.getEncoder().encodeToString(jpeg)
        return ToolResult.success(data).withImage("image_base64", "image/jpeg")
    }

    private suspend fun address(item: SharedItem, file: File, box: SharedInbox): Map<String, Any?> {
        val fileName = if (item.kind == SharedItem.Kind.File) downloadName(item, box.list()) else "${item.id}.txt"
        val link = offerTransfer(
            FileDownload(
                fileName = fileName,
                size = item.sizeBytes,
                mimeType = item.mimeType,
                auditArguments = mapOf("id" to item.id, "name" to fileName),
            ) {
                check(file.isFile) { "It was deleted from the phone meanwhile" }
                file.inputStream()
            },
        ) ?: return mapOf("path" to file.path)
        return mapOf(
            "url" to link.url,
            "expires_in_seconds" to link.expiresInSeconds,
            "command" to CurlCommands.download(link.url, fileName),
        )
    }

    internal companion object {
        const val MAX_SIDE = 1280
        const val MAX_TEXT = 50_000

        private val TEXT_TYPES = setOf("application/json", "application/xml", "application/javascript", "application/x-sh", "application/x-yaml")

        /**
         * Pure: the name [item] is saved under on the computer: its own, with the id added when another
         * of [all] has the same, so fetching both doesn't leave only the second.
         */
        fun downloadName(item: SharedItem, all: List<SharedItem>): String {
            val name = item.name ?: return item.id
            // As the curl command writes it, on a disk that ignores case.
            fun key(s: String) = s.lowercase().map { if (it.isLetterOrDigit() || it in "._- ") it else '_' }
            if (all.none { it.id != item.id && it.name != null && key(it.name) == key(name) }) return name
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            return name.take(dot) + "-" + item.id + name.drop(dot)
        }

        fun isText(mimeType: String): Boolean = mimeType.substringBefore(';').trim().lowercase().let { it.startsWith("text/") || it in TEXT_TYPES }

        /** The first [MAX_TEXT] characters, and whether there are more. */
        fun readText(file: File): Pair<String, Boolean> = file.bufferedReader().use { reader ->
            val buffer = CharArray(MAX_TEXT + 1)
            var length = 0
            while (length < buffer.size) {
                val n = reader.read(buffer, length, buffer.size - length)
                if (n < 0) break
                length += n
            }
            // Not in the middle of an emoji.
            val end = minOf(length, MAX_TEXT).let { if (length > it && buffer[it - 1].isHighSurrogate()) it - 1 else it }
            String(buffer, 0, end) to (length > MAX_TEXT)
        }
    }
}
