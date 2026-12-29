package io.droidmcp.ask

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.RemoteInput
import io.droidmcp.core.support.OwnNotifications

/** Questions and messages from clients as notifications. */
internal class QuestionNotifications(private val context: Context) : QuestionDisplay {

    private val manager get() = NotificationManagerCompat.from(context)

    override fun show(question: UserQuestion): Boolean {
        val lifetime = question.expiresAt - System.currentTimeMillis()
        if (lifetime <= 0) return false
        val notification = base(QUESTIONS, clientName(question.client), question.text, R.string.droid_mcp_ask_public_question, R.string.droid_mcp_ask_public_question_text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setOnlyAlertOnce(true)
            // A group of its own: Android would bundle it with the messages, where it goes unseen.
            .setGroup(tag(question.id))
            .setAutoCancel(false)
            .setTimeoutAfter(lifetime)
            .setDeleteIntent(AnswerReceiver.dismiss(context, question.id))
        question.options.forEachIndexed { index, option ->
            notification.addAction(
                NotificationCompat.Action.Builder(0, option, AnswerReceiver.option(context, question.id, index, option))
                    // The answer is the owner's, not that of whoever picks up a locked phone. Before
                    // Android 12 this does nothing, so AnswerReceiver checks the lock too.
                    .setAuthenticationRequired(true)
                    .build(),
            )
        }
        // Android shows three buttons; with three options, other words can be typed in the app.
        if (question.options.size < UserQuestions.MAX_OPTIONS) {
            notification.addAction(
                NotificationCompat.Action.Builder(0, context.getString(R.string.droid_mcp_ask_reply), AnswerReceiver.reply(context, question.id))
                    .addRemoteInput(RemoteInput.Builder(AnswerReceiver.KEY_TEXT).setLabel(context.getString(R.string.droid_mcp_ask_reply_hint)).build())
                    .setAuthenticationRequired(true)
                    .setAllowGeneratedReplies(false)
                    .build(),
            )
        }
        return post(QUESTIONS, tag(question.id), notification.build())
    }

    override fun hide(id: String) = manager.cancel(tag(id), NOTIFICATION_ID)

    /**
     * After an answer typed in the notification. Android keeps a notification that was replied to
     * until it is posted again, so replace it with a short "sent" that goes away by itself.
     */
    fun showSent(id: String) {
        val sent = NotificationCompat.Builder(context, QUESTIONS.id)
            .setSmallIcon(R.drawable.droid_mcp_ask_icon)
            .setContentTitle(context.getString(R.string.droid_mcp_ask_sent))
            .setSilent(true)
            .setTimeoutAfter(SENT_MS)
            .build()
        post(QUESTIONS, tag(id), sent)
    }

    /** A message that needs no answer. False when notifications are off. */
    fun showMessage(client: String?, title: String, text: String?): Boolean {
        val notification = base(MESSAGES, clientName(client), text.orEmpty(), R.string.droid_mcp_ask_public_message, null)
            .setContentTitle(title)
            .setSubText(clientName(client))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .build()
        makeRoom()
        return post(MESSAGES, MESSAGE_TAG + System.nanoTime(), notification)
    }

    /**
     * Takes down the oldest messages. Android silently drops an app's new notifications once about
     * 50 are showing, which would then hit approvals and questions.
     */
    private fun makeRoom() {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications
                ?.filter { it.tag?.startsWith(MESSAGE_TAG) == true }
                ?.sortedByDescending { it.postTime }
                ?.drop(MAX_MESSAGES_SHOWN - 1)
                ?.forEach { manager.cancel(it.tag, it.id) }
        }
    }

    /** Questions of an earlier process can no longer be answered. */
    fun clearOld() {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications
                ?.filter { it.tag?.startsWith(QUESTION_TAG) == true }
                ?.forEach { manager.cancel(it.tag, it.id) }
        }
    }

    private fun base(channel: Channel, title: String, text: String, @StringRes publicTitle: Int, @StringRes publicText: Int?) =
        NotificationCompat.Builder(context, channel.id)
            .setSmallIcon(R.drawable.droid_mcp_ask_icon)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp())
            // One client's words: get_active_notifications must not show them to another.
            .addExtras(Bundle().apply { putBoolean(OwnNotifications.EXTRA_CLIENT_TEXT, true) })
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, channel.id)
                    .setSmallIcon(R.drawable.droid_mcp_ask_icon)
                    .setContentTitle(context.getString(publicTitle))
                    .apply { publicText?.let { setContentText(context.getString(it)) } }
                    .build(),
            )

    private fun openApp(): PendingIntent? =
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

    private fun clientName(label: String?): String = when (label) {
        null, "primary", "anonymous" -> context.getString(R.string.droid_mcp_ask_client_any)
        else -> label
    }

    private fun post(channel: Channel, tag: String, notification: Notification): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        val system = context.getSystemService(NotificationManager::class.java) ?: return false
        system.createNotificationChannel(
            NotificationChannel(channel.id, context.getString(channel.title), channel.importance)
                .apply { description = context.getString(channel.description) },
        )
        // The user can block just this channel; notify() would then drop it silently.
        if (system.getNotificationChannel(channel.id)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        return try {
            manager.notify(tag, NOTIFICATION_ID, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private class Channel(val id: String, @StringRes val title: Int, @StringRes val description: Int, val importance: Int)

    private companion object {
        const val NOTIFICATION_ID = 1
        const val QUESTION_TAG = "droid-mcp-question:"
        const val MESSAGE_TAG = "droid-mcp-message:"
        const val MAX_MESSAGES_SHOWN = 10
        const val SENT_MS = 3_000L

        fun tag(id: String) = QUESTION_TAG + id

        val QUESTIONS = Channel(
            "droid_mcp_questions", R.string.droid_mcp_ask_channel_questions,
            R.string.droid_mcp_ask_channel_questions_description, NotificationManager.IMPORTANCE_HIGH,
        )
        val MESSAGES = Channel(
            "droid_mcp_messages", R.string.droid_mcp_ask_channel_messages,
            R.string.droid_mcp_ask_channel_messages_description, NotificationManager.IMPORTANCE_DEFAULT,
        )
    }
}
