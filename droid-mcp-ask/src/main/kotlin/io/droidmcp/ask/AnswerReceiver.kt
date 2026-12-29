package io.droidmcp.ask

import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The answer buttons, the reply field and the swipe of a question's notification. */
internal class AnswerReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(EXTRA_ID) ?: return
        val questions = UserQuestions.shared(context)
        if (intent.getBooleanExtra(EXTRA_DISMISS, false)) {
            questions.dismiss(id)
            return
        }
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        // From Android 12 on the button asks for the PIN first, and Android sends the answer a moment
        // before the phone counts as unlocked. Older versions send it without asking, so no waiting there.
        val wait = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) UNLOCK_WAIT_MS else 0L
        val result = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                if (awaitUnlocked(wait) { keyguard?.isDeviceLocked == true }) {
                    answer(context, questions, id, intent)
                } else {
                    // Post it again: a reply leaves a spinner behind.
                    questions.pending.value.firstOrNull { it.id == id }?.let(QuestionNotifications(context)::show)
                }
            } finally {
                result.finish()
            }
        }
    }

    private fun answer(context: Context, questions: UserQuestions, id: String, intent: Intent) {
        val notifications = QuestionNotifications(context)
        val typed = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_TEXT)?.toString()
        val answered = questions.answer(id, typed ?: intent.getStringExtra(EXTRA_ANSWER) ?: return)
        when {
            typed != null && answered -> notifications.showSent(id)
            // Left over from an earlier process, or an empty reply.
            questions.pending.value.none { it.id == id } -> notifications.hide(id)
            else -> questions.pending.value.firstOrNull { it.id == id }?.let(notifications::show)
        }
    }

    companion object {
        const val KEY_TEXT = "text"
        private const val EXTRA_ID = "id"
        private const val UNLOCK_WAIT_MS = 3_000L
        private const val UNLOCK_POLL_MS = 100L

        /** False when [isLocked] still holds after [waitMs]: then nobody proved to be the owner. */
        suspend fun awaitUnlocked(waitMs: Long, isLocked: () -> Boolean): Boolean {
            repeat((waitMs / UNLOCK_POLL_MS).toInt()) {
                if (!isLocked()) return true
                delay(UNLOCK_POLL_MS)
            }
            return !isLocked()
        }

        private const val EXTRA_ANSWER = "answer"
        private const val EXTRA_DISMISS = "dismiss"

        fun option(context: Context, id: String, index: Int, answer: String): PendingIntent =
            pending(context, "option-$index:$id", id) { putExtra(EXTRA_ANSWER, answer) }

        fun dismiss(context: Context, id: String): PendingIntent =
            pending(context, "dismiss:$id", id) { putExtra(EXTRA_DISMISS, true) }

        /** Android fills in the typed text, so this one has to be mutable. */
        fun reply(context: Context, id: String): PendingIntent =
            pending(context, "reply:$id", id, if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)

        /** [action] is unique per question and button, so the buttons don't overwrite each other. */
        private fun pending(
            context: Context,
            action: String,
            id: String,
            mutability: Int = PendingIntent.FLAG_IMMUTABLE,
            extras: Intent.() -> Unit = {},
        ): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, AnswerReceiver::class.java).setAction(action).putExtra(EXTRA_ID, id).apply(extras),
            mutability or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }
}
