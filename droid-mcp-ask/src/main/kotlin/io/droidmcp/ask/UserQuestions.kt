package io.droidmcp.ask

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * A question from a connected client that waits for the user.
 *
 * @property options Up to [UserQuestions.MAX_OPTIONS] offered answers; the user can always type another.
 * @property client Label of the client that asked, as in `callingClient()`.
 * @property expiresAt Wall-clock time from which it can't be answered any more.
 */
data class UserQuestion(
    val id: String,
    val text: String,
    val options: List<String>,
    val client: String?,
    val askedAt: Long,
    val expiresAt: Long,
)

/** How a question ended. */
internal sealed interface Outcome {
    data class Answered(val answer: String) : Outcome
    data object Dismissed : Outcome
    data object Expired : Outcome
    data object Withdrawn : Outcome

    /** The host's screen went away and notifications are off, so the user can't see it any more. */
    data object NotShown : Outcome
}

/** Where questions show up while the host app isn't showing them itself. */
internal interface QuestionDisplay {
    /** False when it can't be shown, e.g. notifications are off. */
    fun show(question: UserQuestion): Boolean
    fun hide(id: String)
}

/**
 * The questions clients ask with `ask_user`, in memory: a question doesn't outlive the process.
 * Each is a notification with the offered answers and a reply field. A host with its own screen
 * collects [pending], calls [answer] or [dismiss], and says with [setShownInApp] when that screen
 * is in front, so a question isn't in both places.
 *
 * While [hasPending], don't let a model tap, type or press notification buttons, or it could answer
 * its own question.
 */
class UserQuestions internal constructor(
    private val display: QuestionDisplay,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val question: UserQuestion) {
        val outcome = CompletableDeferred<Outcome>()
        var settledAt = 0L
    }

    internal sealed interface AskResult {
        data class Asked(val question: UserQuestion) : AskResult
        /** [waiting] is what this client still has open; empty when it asked too often instead. */
        data class TooMany(val waiting: List<UserQuestion>) : AskResult
        data object CannotShow : AskResult
    }

    private val lock = Any()

    /** Asking and taking back at once must not ring the phone without end. */
    private val limit = RateLimit(MAX_PER_WINDOW, WINDOW_MS, now)

    /** Oldest first; settled ones stay for [KEEP_ANSWERS_MS] so their client can fetch the answer. */
    private val entries = LinkedHashMap<String, Entry>()
    private var shownInApp = false

    private val _pending = MutableStateFlow<List<UserQuestion>>(emptyList())

    /** Questions waiting for an answer, oldest first. */
    val pending: StateFlow<List<UserQuestion>> = _pending.asStateFlow()

    /** A question waits for the user right now. */
    fun hasPending(): Boolean = _pending.value.any { it.expiresAt > now() }

    /** The user's answer: one of the options, or their own words. False if the question no longer waits. */
    fun answer(id: String, answer: String): Boolean {
        val text = answer.trim().take(MAX_ANSWER_CHARS)
        return text.isNotEmpty() && settle(id, Outcome.Answered(text))
    }

    /** The user doesn't want to answer. False if the question no longer waits. */
    fun dismiss(id: String): Boolean = settle(id, Outcome.Dismissed)

    /** Whether the host app is in front and shows [pending] itself; otherwise questions are notifications. */
    fun setShownInApp(shown: Boolean): Unit = synchronized(lock) {
        shownInApp = shown
        _pending.value.forEach {
            // Seen nowhere, it would only keep blocking screen control.
            if (shown) display.hide(it.id) else if (!display.show(it)) settle(it.id, Outcome.NotShown)
        }
    }

    /**
     * Drops everything [client] asked, answers included. Call it when a client is removed or gets a
     * new token: whoever has its label next must not read the old one's answers.
     */
    fun forget(client: String): Unit = synchronized(lock) {
        _pending.value.filter { it.client == client }.forEach { settle(it.id, Outcome.Withdrawn) }
        entries.values.removeAll { it.question.client == client }
    }

    internal fun ask(client: String?, text: String, options: List<String>, lifetimeMs: Long): AskResult = synchronized(lock) {
        prune()
        val waiting = _pending.value
        val own = waiting.filter { it.client == client }
        if (own.size >= MAX_WAITING_PER_CLIENT || waiting.size >= MAX_WAITING) return AskResult.TooMany(own)
        if (!limit.allow(client)) return AskResult.TooMany(emptyList())
        val question = UserQuestion(UUID.randomUUID().toString().take(ID_CHARS), text, options, client, now(), now() + lifetimeMs)
        if (!shownInApp && !display.show(question)) return AskResult.CannotShow
        entries[question.id] = Entry(question)
        _pending.value = waiting + question
        scope.launch {
            delay(lifetimeMs)
            settle(question.id, Outcome.Expired)
        }
        AskResult.Asked(question)
    }

    /**
     * The question [client] asked as [id]. Without an id its newest one that still waits, else its
     * newest. Other clients' questions don't exist for it.
     */
    internal fun find(client: String?, id: String?): UserQuestion? = synchronized(lock) {
        prune()
        val own = entries.values.filter { it.question.client == client }
        val entry = if (id != null) own.firstOrNull { it.question.id == id } else own.lastOrNull { !it.outcome.isCompleted } ?: own.lastOrNull()
        entry?.question
    }

    /** Waits up to [waitMs] for how [id] ends; null while it's still open. */
    internal suspend fun await(id: String, waitMs: Long): Outcome? {
        val entry = synchronized(lock) { entries[id] } ?: return Outcome.Expired
        // A phone that slept through the timer: the time counts, not the timer.
        if (entry.question.expiresAt <= now()) settle(id, Outcome.Expired)
        return withTimeoutOrNull(waitMs.coerceAtLeast(1)) { entry.outcome.await() }
    }

    /** The client no longer needs an answer. */
    internal fun withdraw(id: String): Boolean = settle(id, Outcome.Withdrawn)

    private fun settle(id: String, outcome: Outcome): Boolean = synchronized(lock) {
        val entry = entries[id] ?: return false
        val real = if (entry.question.expiresAt <= now()) Outcome.Expired else outcome
        if (!entry.outcome.complete(real)) return false
        entry.settledAt = now()
        _pending.value = _pending.value.filterNot { it.id == id }
        display.hide(id)
        real == outcome
    }

    private fun prune() {
        val time = now()
        _pending.value.filter { it.expiresAt <= time }.forEach { settle(it.id, Outcome.Expired) }
        entries.values.removeAll { it.outcome.isCompleted && time - it.settledAt > KEEP_ANSWERS_MS }
    }

    companion object {
        /** As many as a notification has buttons for. */
        const val MAX_OPTIONS = 3

        internal const val MAX_WAITING_PER_CLIENT = 3
        internal const val MAX_WAITING = 10
        internal const val MAX_PER_WINDOW = 10
        internal const val WINDOW_MS = 5 * 60_000L
        internal const val KEEP_ANSWERS_MS = 60 * 60 * 1000L
        private const val MAX_ANSWER_CHARS = 4000
        private const val ID_CHARS = 8

        @Volatile
        private var instance: UserQuestions? = null

        /** The process's one set of questions, shared by the tools, the notifications and the host's screen. */
        fun shared(context: Context): UserQuestions = instance ?: synchronized(this) {
            instance ?: UserQuestions(
                QuestionNotifications(context.applicationContext ?: context).also { it.clearOld() },
                CoroutineScope(SupervisorJob() + Dispatchers.Default),
            ).also { instance = it }
        }
    }
}
