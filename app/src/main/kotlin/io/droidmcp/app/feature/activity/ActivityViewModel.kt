package io.droidmcp.app.feature.activity

import androidx.lifecycle.viewModelScope
import io.droidmcp.app.R
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.audit.AuditExport
import io.droidmcp.audit.AuditQuery
import io.droidmcp.audit.ToolCallStats
import io.droidmcp.core.ToolCallAudit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** What the Activity screen needs from the audit log. */
interface ActivityLog {
    /** Calls matching [query], newest first, at most [limit]. */
    fun observe(query: AuditQuery, limit: Int): Flow<List<ToolCallAudit>>

    /** Client labels that appear in the log (null for in-process calls). */
    fun observeClients(): Flow<List<String?>>

    /** Tool names that appear in the log, alphabetically. */
    fun observeToolNames(): Flow<List<String>>

    suspend fun clear()

    /** Every call matching [query], oldest first, for an export. */
    suspend fun find(query: AuditQuery): List<ToolCallAudit>

    /** Per-tool totals for the calls matching [query]. */
    fun observeStats(query: AuditQuery): Flow<List<ToolCallStats>>

    /** [rows] as text to share: CSV for a spreadsheet, else a JSON array. */
    fun format(rows: List<ToolCallAudit>, csv: Boolean): String = if (csv) AuditExport.csv(rows) else AuditExport.json(rows)
}

/** One query's outcome: its rows, or the failure that ended it. */
private sealed interface FeedResult {
    data class Rows(val rows: List<ToolCallAudit>) : FeedResult
    data object Failed : FeedResult
}

/**
 * @param lockedClient Show only this client's calls, for good: the screen opened from Computers
 *   is titled with that computer's name, so its filters must never show anyone else's calls.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ActivityViewModel(
    private val log: ActivityLog,
    lockedClient: String? = null,
    private val searchDebounceMs: Long = SEARCH_DEBOUNCE_MS,
) : MviViewModel<ActivityState, ActivityIntent, ActivityEffect>(
    ActivityState(client = lockedClient, clientLocked = lockedClient != null, feedLimit = FEED_LIMIT),
) {

    private val query = MutableStateFlow(currentState.query)

    init {
        viewModelScope.launch {
            query
                .debounce { if (it.text == null) 0L else searchDebounceMs }
                .distinctUntilChanged()
                .flatMapLatest { q ->
                    // Caught per query, so the next filter or search change queries again.
                    log.observe(q, FEED_LIMIT + 1)
                        .map<List<ToolCallAudit>, FeedResult> { FeedResult.Rows(it) }
                        .catch { emit(FeedResult.Failed) }
                }
                .collect { result ->
                    when (result) {
                        is FeedResult.Rows -> setState {
                            copy(
                                feedLoaded = true,
                                error = null,
                                items = result.rows.take(FEED_LIMIT).toItems(),
                                // One row past the limit proves older matches exist.
                                capped = result.rows.size > FEED_LIMIT,
                            )
                        }
                        FeedResult.Failed -> setState { copy(feedLoaded = true, error = Strings.get(R.string.activity_read_error), items = emptyList(), capped = false) }
                    }
                }
        }
        viewModelScope.launch {
            // The status chips only narrow the list; the totals cover every outcome so the success rate means something.
            query
                .map { it.copy(success = null) }
                .debounce { if (it.text == null) 0L else searchDebounceMs }
                .distinctUntilChanged()
                .flatMapLatest { q ->
                    log.observeStats(q)
                        .map<List<ToolCallStats>, ActivityStats?> { ActivityStats(it) }
                        .catch { emit(null) }
                }
                .collect { setState { copy(stats = it) } }
        }
        viewModelScope.launch {
            combine(log.observeClients(), log.observeToolNames()) { clients, tools -> clients to tools }
                // Without these lists only the menus are missing; assume there may be calls.
                .catch { setState { copy(clients = emptyList(), tools = emptyList(), logEmpty = false) } }
                .collect { (clients, tools) ->
                    setState {
                        copy(
                            clients = clients.filterNotNull().sorted(),
                            tools = tools,
                            logEmpty = clients.isEmpty(),
                        )
                    }
                }
        }
    }

    override fun onIntent(intent: ActivityIntent) {
        when (intent) {
            is ActivityIntent.SetFilter -> updateQuery { copy(filter = intent.filter) }
            is ActivityIntent.SetClient -> if (!currentState.clientLocked) updateQuery { copy(client = intent.client) }
            is ActivityIntent.SetTool -> updateQuery { copy(tool = intent.tool) }
            is ActivityIntent.SetSearch -> updateQuery { copy(search = intent.text.take(MAX_SEARCH_CHARS)) }
            is ActivityIntent.SetSearchOpen -> updateQuery {
                if (intent.open) copy(searchOpen = true) else copy(searchOpen = false, search = "")
            }
            ActivityIntent.ClearFilters -> updateQuery {
                copy(
                    filter = ActivityFilter.All,
                    client = if (clientLocked) client else null,
                    tool = null,
                    search = "",
                    searchOpen = false,
                )
            }
            is ActivityIntent.Select -> setState { copy(selected = intent.item) }
            ActivityIntent.DismissDetail -> setState { copy(selected = null) }
            ActivityIntent.AskClear -> setState { copy(confirmClear = true) }
            ActivityIntent.CancelClear -> setState { copy(confirmClear = false) }
            ActivityIntent.ConfirmClear -> {
                // Clearing deletes every client's calls; a locked view never offers it.
                if (currentState.clientLocked) return
                setState { copy(confirmClear = false) }
                viewModelScope.launch {
                    log.clear()
                    emit(ActivityEffect.DeleteExports)
                    emit(ActivityEffect.Message(Strings.get(R.string.activity_cleared)))
                }
            }
            ActivityIntent.ToggleStats -> setState { copy(statsOpen = !statsOpen) }
            is ActivityIntent.Export -> viewModelScope.launch {
                val state = currentState
                val rows = runCatching { log.find(state.query) }.getOrElse {
                    emit(ActivityEffect.Message(Strings.get(R.string.activity_read_error)))
                    return@launch
                }.filter { state.filter.matches(it.outcome()) }
                if (rows.isEmpty()) {
                    val none = if (state.filtered) R.string.activity_export_none_match else R.string.activity_nothing_to_export
                    emit(ActivityEffect.Message(Strings.get(none)))
                } else {
                    emit(ActivityEffect.Share(log.format(rows, intent.csv), intent.csv))
                }
            }
        }
    }

    private fun updateQuery(transform: ActivityState.() -> ActivityState) {
        setState(transform)
        query.value = currentState.query
    }

    private companion object {
        const val FEED_LIMIT = 500
        const val SEARCH_DEBOUNCE_MS = 250L

        /** Far below SQLite's LIKE pattern limit; nobody searches a log with more. */
        const val MAX_SEARCH_CHARS = 200
    }
}
