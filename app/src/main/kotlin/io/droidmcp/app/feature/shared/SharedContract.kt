package io.droidmcp.app.feature.shared

import androidx.annotation.StringRes
import io.droidmcp.app.R
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.share.ShareProblem
import io.droidmcp.share.ShareProgress
import io.droidmcp.share.ShareResult
import io.droidmcp.share.SharedItem

data class SharedState(
    /** Null until read. */
    val items: List<SharedItem>? = null,
    val status: ServerStatus = ServerStatus.Stopped,
    /** Something is being copied from the sharing app. */
    val saving: Boolean = false,
    /** How far it is; null until the first file starts. */
    val progress: ShareProgress? = null,
    /** Names of files the sending app may not be allowed to read itself, while the user decides on them. */
    val unsure: List<String>? = null,
    /** What the last share came to; null when the screen was opened to look. */
    val result: ShareResult? = null,
    val confirmClear: Boolean = false,
) {
    /** Computers can't fetch anything now, and the user can change that here. */
    val serverOff: Boolean get() = status is ServerStatus.Stopped || status is ServerStatus.Failed

    /** Why the server is up but not reachable right now, or null. */
    val pausedReason: String? get() = (status as? ServerStatus.Paused)?.detail?.trimEnd('.', '。')

    /** One line for each kind of trouble in the last share. */
    @get:StringRes
    val problems: List<Int>
        get() {
            val r = result ?: return emptyList()
            if (r.saved.isEmpty() && r.failed.isEmpty()) return listOf(R.string.shared_nothing)
            return r.failed.distinct().map {
                when (it) {
                    ShareProblem.NoSpace -> R.string.shared_problem_space
                    ShareProblem.Unreadable -> R.string.shared_problem_unreadable
                    ShareProblem.InboxFull -> R.string.shared_problem_full
                    ShareProblem.NotConfirmed -> R.string.shared_problem_not_confirmed
                }
            }
        }

    /** Copied part of the current file, 0 to 1; null when its size isn't known. */
    val fraction: Float?
        get() {
            val p = progress ?: return null
            val total = p.totalBytes ?: return null
            return (p.bytes.toFloat() / total).coerceIn(0f, 1f)
        }
}

sealed interface SharedIntent {
    data class Delete(val id: String) : SharedIntent
    data object AskClear : SharedIntent
    data object CancelClear : SharedIntent
    data object ConfirmClear : SharedIntent
    data object StartServer : SharedIntent

    /** The answer about [SharedState.unsure]. */
    data class AnswerUnsure(val save: Boolean) : SharedIntent
}
