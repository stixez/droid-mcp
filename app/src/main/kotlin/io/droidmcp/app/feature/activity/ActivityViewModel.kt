package io.droidmcp.app.feature.activity

import androidx.lifecycle.viewModelScope
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.audit.AuditQuery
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
    suspend fun exportJson(): String
}

/**
 * @param initialClient Start filtered to this client, e.g. when opened from Computers.
 */
@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ActivityViewModel(
    private val log: ActivityLog,
    initialClient: String? = null,
    private val searchDebounceMs: Long = SEARCH_DEBOUNCE_MS,
) : MviViewModel<ActivityState, ActivityIntent, ActivityEffect>(
    ActivityState(client = initialClient, feedLimit = FEED_LIMIT),
) {

    private val query = MutableStateFlow(currentState.query)

    init {
        viewModelScope.launch {
            query
                .debounce { if (it.text == null) 0L else searchDebounceMs }
                .distinctUntilChanged()
                .flatMapLatest { q -> log.observe(q, FEED_LIMIT) }
                .catch { setState { copy(loading = false, error = READ_ERROR) } }
                .collect { rows ->
                    setState { copy(loading = false, error = null, items = rows.toItems(), capped = rows.size >= FEED_LIMIT) }
                }
        }
        viewModelScope.launch {
            combine(log.observeClients(), log.observeToolNames()) { clients, tools -> clients to tools }
                .catch { setState { copy(loading = false, error = READ_ERROR) } }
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
            is ActivityIntent.SetClient -> updateQuery { copy(client = intent.client) }
            is ActivityIntent.SetTool -> updateQuery { copy(tool = intent.tool) }
            is ActivityIntent.SetSearch -> updateQuery { copy(search = intent.text) }
            is ActivityIntent.SetSearchOpen -> updateQuery {
                if (intent.open) copy(searchOpen = true) else copy(searchOpen = false, search = "")
            }
            ActivityIntent.ClearFilters -> updateQuery {
                copy(filter = ActivityFilter.All, client = null, tool = null, search = "", searchOpen = false)
            }
            is ActivityIntent.Select -> setState { copy(selected = intent.item) }
            ActivityIntent.DismissDetail -> setState { copy(selected = null) }
            ActivityIntent.AskClear -> setState { copy(confirmClear = true) }
            ActivityIntent.CancelClear -> setState { copy(confirmClear = false) }
            ActivityIntent.ConfirmClear -> {
                setState { copy(confirmClear = false) }
                viewModelScope.launch {
                    log.clear()
                    emit(ActivityEffect.DeleteExports)
                    emit(ActivityEffect.Message("Activity cleared"))
                }
            }
            ActivityIntent.Export -> viewModelScope.launch {
                if (currentState.logEmpty) {
                    emit(ActivityEffect.Message("Nothing to export yet"))
                } else {
                    emit(ActivityEffect.ShareJson(log.exportJson()))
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
        const val READ_ERROR = "Couldn't read the activity log."
    }
}
