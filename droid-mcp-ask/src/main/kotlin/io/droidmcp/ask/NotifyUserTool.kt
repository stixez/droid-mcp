package io.droidmcp.ask

import android.content.Context
import io.droidmcp.core.McpTool
import io.droidmcp.core.OutputSchema
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolResult
import io.droidmcp.core.callingClient

/** Shows a notification that needs no answer, at most [MAX_PER_WINDOW] in five minutes per client. Output: `shown`. */
class NotifyUserTool internal constructor(
    private val limit: RateLimit,
    private val show: (client: String?, title: String, text: String?) -> Boolean,
) : McpTool {

    constructor(context: Context) : this(SHARED_LIMIT, { client, title, text -> QuestionNotifications(context).showMessage(client, title, text) })

    override val name = "notify_user"
    override val description = "Show a notification on the phone, for example when a long task is done or needs attention. Returns at once; to get an answer, use ask_user."
    override val parameters = listOf(
        ToolParameter("title", "Short title, up to $MAX_TITLE_CHARS characters", ParameterType.STRING, required = true),
        ToolParameter("text", "Details, up to $MAX_TEXT_CHARS characters", ParameterType.STRING),
    )
    override val annotations = ToolAnnotations()
    override val outputSchema = OutputSchema.obj { boolean("shown") }

    override suspend fun execute(params: Map<String, Any>): ToolResult {
        val title = clean(params["title"]?.toString().orEmpty())
        if (title.isEmpty()) return ToolResult.error("title is required")
        if (title.length > MAX_TITLE_CHARS) return ToolResult.error("title is longer than $MAX_TITLE_CHARS characters")
        val text = clean(params["text"]?.toString().orEmpty(), keepLines = true)
        if (text.length > MAX_TEXT_CHARS) return ToolResult.error("text is longer than $MAX_TEXT_CHARS characters")
        val client = callingClient()
        if (!limit.allow(client)) return ToolResult.error("too_many_messages", "At most $MAX_PER_WINDOW messages in 5 minutes. Put several things in one.")
        if (!show(client, title, text.ifEmpty { null })) return ToolResult.error("cannot_notify", "Notifications are off for this app on the phone")
        return ToolResult.success(mapOf("shown" to true))
    }

    internal companion object {
        const val MAX_TITLE_CHARS = 100

        /** Android cuts notification text at 1024 characters, without saying so. */
        const val MAX_TEXT_CHARS = 1000
        const val MAX_PER_WINDOW = 10

        /** One for all instances: the host builds the tools again on every server start. */
        private val SHARED_LIMIT = RateLimit(MAX_PER_WINDOW, 5 * 60_000L)
    }
}

/** At most [max] uses per client in [windowMs]. */
internal class RateLimit(private val max: Int, private val windowMs: Long, private val now: () -> Long = System::currentTimeMillis) {
    private val uses = HashMap<String?, ArrayDeque<Long>>()

    @Synchronized
    fun allow(client: String?): Boolean {
        val time = now()
        val recent = uses.getOrPut(client) { ArrayDeque() }
        while (recent.isNotEmpty() && time - recent.first() >= windowMs) recent.removeFirst()
        if (recent.size >= max) return false
        recent.addLast(time)
        return true
    }
}

/**
 * [value] without control, zero-width and direction characters, which can make text look different
 * from what it is. The zero-width joiner stays: it only glues emoji together.
 */
internal fun clean(value: String, keepLines: Boolean = false): String = buildString {
    value.replace("\r\n", "\n").forEach { c ->
        when {
            c == '\n' && keepLines -> append(c)
            c.isWhitespace() -> append(' ')
            c == '\u200D' -> append(c)
            c.isISOControl() || c.category == CharCategory.FORMAT -> Unit
            else -> append(c)
        }
    }
}.trim()
