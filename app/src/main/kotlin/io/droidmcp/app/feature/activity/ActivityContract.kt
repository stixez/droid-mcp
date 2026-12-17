package io.droidmcp.app.feature.activity

import androidx.annotation.StringRes
import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.audit.AuditQuery
import io.droidmcp.audit.ToolCallStats
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.protocol.McpProtocolImpl
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import io.droidmcp.app.core.time.startOfDay

/** Status chips. Calls that didn't run because of the approval prompt aren't failures. */
enum class ActivityFilter(@StringRes val labelRes: Int) {
    All(R.string.activity_filter_all),
    Failed(R.string.activity_filter_failed),
    NotRun(R.string.activity_filter_not_run),
    ;

    val label: String get() = Strings.get(labelRes)

    fun matches(outcome: CallOutcome): Boolean = when (this) {
        All -> true
        Failed -> outcome == CallOutcome.Failed
        NotRun -> outcome == CallOutcome.Declined || outcome == CallOutcome.NotAnswered
    }
}

/**
 * Totals for the calls matching the computer, tool and search filters (not the status chips),
 * over the whole log rather than the rows on screen.
 */
data class ActivityStats(val tools: List<ToolCallStats>) {
    val calls: Int = tools.sumOf { it.calls }
    val failures: Int = tools.sumOf { it.failures }

    /** Mean duration across every call, in ms; 0 with no calls. */
    val averageMs: Long = if (calls == 0) 0 else tools.sumOf { it.averageMs * it.calls } / calls

    /** Share of calls that succeeded, 0–100, rounded down so 99.9 % never shows as 100. */
    val successPercent: Int = if (calls == 0) 100 else ((calls - failures) * 100L / calls).toInt()
}

/** How a call ended, as the log shows it. */
enum class CallOutcome {
    Succeeded,

    /** The tool ran and reported an error. */
    Failed,

    /** The person tapped Deny on the phone. */
    Declined,

    /**
     * Stopped before running without a Deny: nobody answered, the phone couldn't ask, or the
     * computer isn't allowed that tool.
     */
    NotAnswered,
}

/** Classifies a logged call from its success flag and error envelope. */
fun callOutcome(success: Boolean, error: String?): CallOutcome = when {
    success -> CallOutcome.Succeeded
    error != null && error.startsWith(McpProtocolImpl.TOOL_NOT_ALLOWED) -> CallOutcome.NotAnswered
    error == null || !error.startsWith(DECLINED_CODE) -> CallOutcome.Failed
    error.startsWith(USER_DECLINED) -> CallOutcome.Declined
    else -> CallOutcome.NotAnswered
}

fun ToolCallAudit.outcome(): CallOutcome = callOutcome(success, errorMessage)

private const val DECLINED_CODE = "tool_call_declined"

/** The core's wording when the confirmer returned false, which the app does only for a Deny. */
private const val USER_DECLINED = "tool_call_declined: The user didn't approve"

/** One row of the feed, keyed by timestamp + name (the audit table has no exposed id). */
data class ActivityItem(
    val key: String,
    val toolName: String,
    val client: String?,
    val timestamp: Long,
    val success: Boolean,
    val error: String?,
    val durationMs: Long,
    /** Pretty-printed arguments, or null when the call had none. */
    val arguments: String?,
) {
    val outcome: CallOutcome get() = callOutcome(success, error)

    /** The error without its `code: ` prefix, for calls that didn't get past the approval step. */
    val reason: String? get() = error?.substringAfter(": ", missingDelimiterValue = error)
}

/** A day heading and its calls. */
data class ActivityDay(val dayStart: Long, val items: List<ActivityItem>)

data class ActivityState(
    /** The first feed query has answered (with rows or an error). */
    val feedLoaded: Boolean = false,
    /** Calls matching [client], [tool] and [search], newest first (status is applied on top). */
    val items: List<ActivityItem> = emptyList(),
    val filter: ActivityFilter = ActivityFilter.All,
    /** Only this client's calls; null for every client. */
    val client: String? = null,
    /** [client] is fixed (the per-computer view): no computer menu, and Clear filters keeps it. */
    val clientLocked: Boolean = false,
    /** Only calls to this tool; null for every tool. */
    val tool: String? = null,
    val search: String = "",
    val searchOpen: Boolean = false,
    /** Clients and tools that appear in the log, for the filter menus. */
    val clients: List<String> = emptyList(),
    val tools: List<String> = emptyList(),
    /** The log has no calls at all (as opposed to none matching the filters); null until known. */
    val logEmpty: Boolean? = null,
    /** The query hit [feedLimit], so older matching calls aren't shown. */
    val capped: Boolean = false,
    val feedLimit: Int = 0,
    /** The log couldn't be read. */
    val error: String? = null,
    val selected: ActivityItem? = null,
    val confirmClear: Boolean = false,
    /** Totals for the current filters; null until read, or when they can't be. */
    val stats: ActivityStats? = null,
    /** The per-tool breakdown under the totals is open. */
    val statsOpen: Boolean = false,
) {
    val visible: List<ActivityItem>
        get() = if (filter == ActivityFilter.All) items else items.filter { filter.matches(it.outcome) }

    val days: List<ActivityDay>
        get() = visible.groupBy { startOfDay(it.timestamp) }.map { (day, items) -> ActivityDay(day, items) }

    /** Waiting for the feed or for whether the log has anything, so neither "Nothing yet" nor the list flashes. */
    val loading: Boolean get() = !feedLoaded || logEmpty == null

    /** Filters the user chose; a locked client doesn't count, Clear filters can't remove it. */
    val filtered: Boolean
        get() = filter != ActivityFilter.All || (client != null && !clientLocked) || tool != null || search.isNotBlank()

    /** What the database query needs; the status chip only narrows between failures in memory. */
    val query: AuditQuery
        get() = AuditQuery(
            client = client,
            tool = tool,
            success = if (filter == ActivityFilter.All) null else false,
            text = search.trim().ifEmpty { null },
        )
}

sealed interface ActivityIntent {
    data class SetFilter(val filter: ActivityFilter) : ActivityIntent
    data class SetClient(val client: String?) : ActivityIntent
    data class SetTool(val tool: String?) : ActivityIntent
    data class SetSearch(val text: String) : ActivityIntent
    data class SetSearchOpen(val open: Boolean) : ActivityIntent
    data object ClearFilters : ActivityIntent
    data class Select(val item: ActivityItem) : ActivityIntent
    data object DismissDetail : ActivityIntent
    data object AskClear : ActivityIntent
    data object CancelClear : ActivityIntent
    data object ConfirmClear : ActivityIntent
    data object ToggleStats : ActivityIntent

    /** Share the calls the filters show, every one rather than the newest on screen, as CSV or JSON. */
    data class Export(val csv: Boolean) : ActivityIntent
}

sealed interface ActivityEffect {
    data class Share(val text: String, val csv: Boolean) : ActivityEffect
    data class Message(val text: String) : ActivityEffect

    /** Remove exported files, which hold the same sensitive arguments as the log. */
    data object DeleteExports : ActivityEffect
}

private val prettyJson = Json { prettyPrint = true }

/**
 * Pure: audit rows (newest first) to feed items. Two calls can share timestamp, name and duration,
 * so repeats get a counter; counting from the oldest keeps existing keys stable as rows arrive.
 */
fun List<ToolCallAudit>.toItems(): List<ActivityItem> {
    val seen = HashMap<String, Int>()
    return asReversed()
        .map { row ->
            val base = "${row.timestamp}-${row.toolName}-${row.durationMs}"
            val n = (seen[base] ?: 0) + 1
            seen[base] = n
            row.toItem(if (n == 1) base else "$base#$n")
        }
        .asReversed()
}

fun ToolCallAudit.toItem(key: String): ActivityItem = ActivityItem(
    key = key,
    toolName = toolName,
    client = clientLabel,
    timestamp = timestamp,
    success = success,
    error = errorMessage,
    durationMs = durationMs,
    arguments = argumentsJson?.let(::prettyArguments),
)

internal fun prettyArguments(raw: String): String? {
    val parsed = runCatching { Json.parseToJsonElement(raw) }.getOrNull() ?: return raw
    val text = prettyJson.encodeToString(JsonElement.serializer(), parsed)
    return if (text == "{}") null else text
}

