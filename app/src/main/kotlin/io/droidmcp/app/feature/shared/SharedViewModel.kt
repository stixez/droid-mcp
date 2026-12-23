package io.droidmcp.app.feature.shared

import androidx.lifecycle.viewModelScope
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.app.data.server.ServerControl
import io.droidmcp.app.data.shared.SharedStore
import io.droidmcp.share.ShareProgress
import io.droidmcp.share.ShareResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * @param receive Copies what another app just shared; null when the screen was opened to look. Runs
 *   once, and stops with the screen: Android takes the access to the files away then.
 */
class SharedViewModel(
    private val store: SharedStore,
    private val server: ServerControl,
    receive: (suspend (confirm: suspend (List<String>) -> Boolean, onProgress: (ShareProgress) -> Unit) -> ShareResult)? = null,
) : MviViewModel<SharedState, SharedIntent, Nothing>(SharedState(saving = receive != null)) {

    /** Completed with the user's answer about [SharedState.unsure]. */
    private val answer = CompletableDeferred<Boolean>()

    init {
        viewModelScope.launch { store.items.collect { setState { copy(items = it) } } }
        viewModelScope.launch { server.status.collect { setState { copy(status = it) } } }
        if (receive != null) {
            viewModelScope.launch {
                val result = receive(::askUser) { p -> setState { copy(progress = p) } }
                setState { copy(saving = false, progress = null, result = result) }
            }
        }
    }

    private suspend fun askUser(names: List<String>): Boolean {
        setState { copy(unsure = names) }
        // Not forever: screen control is refused while it waits.
        return (withTimeoutOrNull(ANSWER_TIMEOUT_MS) { answer.await() } ?: false).also { setState { copy(unsure = null) } }
    }

    override fun onIntent(intent: SharedIntent) {
        when (intent) {
            is SharedIntent.Delete -> viewModelScope.launch { store.delete(setOf(intent.id)) }
            SharedIntent.AskClear -> setState { copy(confirmClear = true) }
            SharedIntent.CancelClear -> setState { copy(confirmClear = false) }
            SharedIntent.ConfirmClear -> {
                setState { copy(confirmClear = false) }
                viewModelScope.launch { store.clear() }
            }
            SharedIntent.StartServer -> server.start()
            is SharedIntent.AnswerUnsure -> answer.complete(intent.save)
        }
    }

    private companion object {
        const val ANSWER_TIMEOUT_MS = 2 * 60_000L
    }
}
