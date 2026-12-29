package io.droidmcp.app.confirm

import android.Manifest
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import io.droidmcp.app.MainActivity
import io.droidmcp.app.R
import io.droidmcp.app.service.nameNotificationChannel
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.core.ToolCallConfirmer
import io.droidmcp.core.ToolCallNotAnswered
import io.droidmcp.core.ToolCallRequest
import io.droidmcp.core.support.OwnNotifications
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** A risky call waiting for the user, in words a person can judge. */
data class PendingConfirmation(
    val id: Int,
    /** Short question: "Allow send message?" */
    val title: String,
    /** Who is asking: "A connected client" or the pairing label. */
    val requester: String,
    /** Every argument, long values cut with the cut stated: fits a notification. */
    val detail: String,
    /** Every argument in full, escaped the same way. What the dialog shows on "Show all". */
    val fullDetail: String = detail,
    val toolName: String,
    val clientLabel: String?,
    /** Wall-clock time this request is declined automatically. */
    val expiresAt: Long = 0L,
    /**
     * The tool taps, types or presses buttons in any app ([ConfirmationCenter.UI_DRIVERS]):
     * no "Always", and "1 hour" comes with [SCREEN_CONTROL_WARNING].
     */
    val screenControl: Boolean = false,
    /**
     * "1 hour" and "Always" are offered. False for a computer with its own approval level, which
     * asks each time (a remembered approval would undo the stricter setting), and for tools in
     * [ConfirmationCenter.ALWAYS_ASK].
     */
    val canRemember: Boolean = true,
) {
    /** Some value is cut in [detail], so approving needs the dialog, where it can be read whole. */
    val clipped: Boolean get() = detail != fullDetail

    companion object {
        val SCREEN_CONTROL_WARNING: String get() = Strings.get(R.string.approval_screen_control_warning)
    }
}

/**
 * Asks the person holding the phone before a client runs a tool that sends, deletes or changes
 * something. In the app it's a dialog; otherwise a heads-up notification with Allow and Deny.
 * No answer within [timeoutMs] counts as Deny, and the client gets `tool_call_declined`, with a
 * detail that says nobody answered (see [ToolCallNotAnswered]) so the log doesn't blame the user.
 */
class ConfirmationCenter(
    private val context: Context,
    private val isAppInForeground: () -> Boolean,
    /** Remembered approvals; null in tests that only exercise the prompt. */
    private val policy: ApprovalPolicy? = null,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** A client's own question (`ask_user`) waits for the user, who must be the one to answer it. */
    private val clientQuestion: () -> Boolean = { false },
) : ToolCallConfirmer {

    /**
     * Random per process. Notification buttons carry it, so a button left over from an earlier
     * process can't answer a new request that happens to reuse its id.
     */
    val session: Long = SecureRandom().nextLong()

    private val nextId = AtomicInteger(1)

    /**
     * Whether a client (by label) has its own approval level, set on its computer. Remembered
     * approvals ("1 hour", "Always") don't cover such a client and it isn't offered them, so a
     * tool someone allowed "Always" for their own laptop still asks for a computer set to ask.
     */
    @Volatile
    var hasOwnApprovals: (clientLabel: String?) -> Boolean = { false }
    private val waiting = ConcurrentHashMap<Int, CompletableDeferred<Boolean>>()
    private val notified = ConcurrentHashMap.newKeySet<Int>()

    private val _pending = MutableStateFlow<List<PendingConfirmation>>(emptyList())

    /** Calls waiting for an answer, oldest first. The app shows the first one as a dialog. */
    val pending: StateFlow<List<PendingConfirmation>> = _pending.asStateFlow()

    init {
        // Approvals from a previous process can no longer be answered; clear them.
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.activeNotifications
                ?.filter { it.tag == NOTIFICATION_TAG }
                ?.forEach { NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, it.id) }
        }
    }

    /** An approval, or another question ([whileAsking]), is waiting for the user. */
    fun hasPending(): Boolean = _pending.value.isNotEmpty() || questions.get() > 0 || clientQuestion()

    /** One of our own screens asks something ([whileAsking]); clients' questions and approvals don't count. */
    fun isAsking(): Boolean = questions.get() > 0

    /** Questions the app's screens ask that a model must not answer either. */
    private val questions = AtomicInteger(0)

    /** Runs [ask], which waits for the user's answer on a screen, with [UI_DRIVERS] refused meanwhile. */
    suspend fun <T> whileAsking(ask: suspend () -> T): T {
        questions.incrementAndGet()
        try {
            return ask()
        } finally {
            questions.decrementAndGet()
        }
    }

    override suspend fun confirm(request: ToolCallRequest): Boolean {
        // A model must never answer its own approval: while one waits, tools that can tap, type,
        // press notification buttons or cover the screen are refused, even if approved before.
        if (request.toolName in UI_DRIVERS && hasPending()) throw ToolCallNotAnswered(BLOCKED_WHILE_PENDING)
        val own = runCatching { hasOwnApprovals(request.clientLabel) }.getOrDefault(true)
        // Approved earlier "for 1 hour" or "always": run without asking.
        if (!own && policy?.isPreApproved(request.toolName) == true) return true
        val id = nextId.getAndIncrement()
        val item = describe(id, request).copy(expiresAt = System.currentTimeMillis() + timeoutMs, canRemember = !own && request.toolName !in ALWAYS_ASK)
        val answer = CompletableDeferred<Boolean>()
        waiting[id] = answer
        _pending.update { it + item }
        if (!isAppInForeground() && !postNotification(item)) {
            // Nowhere to ask: no app on screen and approvals can't be shown. Refuse rather than wait.
            finish(id)
            throw ToolCallNotAnswered(COULD_NOT_ASK)
        }
        val allowed = try {
            withTimeoutOrNull(timeoutMs) { answer.await() }
                ?: throw ToolCallNotAnswered("Nobody answered on the phone within ${timeoutMs / 1000} s. It did not run.")
        } finally {
            finish(id)
        }
        // Another request can have joined while this one waited; allowing this tap must not let it answer that.
        if (allowed && request.toolName in UI_DRIVERS && hasPending()) throw ToolCallNotAnswered(BLOCKED_WHILE_PENDING)
        return allowed
    }

    /**
     * The user's answer, from the dialog or a notification action of this [session]. An Allow
     * with a longer [scope] also covers later calls to the same tool.
     */
    fun answer(id: Int, allow: Boolean, session: Long = this.session, scope: ApprovalScope = ApprovalScope.Once) {
        if (session != this.session) return
        if (allow && scope != ApprovalScope.Once) {
            _pending.value.firstOrNull { it.id == id }?.takeIf { it.canRemember }?.let { policy?.remember(it.toolName, scope) }
        }
        waiting[id]?.complete(allow)
    }

    /** The app came back: its dialog takes over, so drop the duplicate notifications. */
    fun onAppForegrounded() {
        notified.toList().forEach { id ->
            notified.remove(id)
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, id)
        }
    }

    /** The app left the screen while requests wait: move them to notifications. */
    fun onAppBackgrounded() {
        _pending.value.filter { it.id !in notified }.forEach { item ->
            // Notifications are off: nowhere left to answer, so refuse now instead of letting the
            // client wait out the timeout (confirm() does the same for a new request). Not a Deny:
            // the user never answered, so say so rather than complete(false).
            if (!postNotification(item)) waiting[item.id]?.completeExceptionally(ToolCallNotAnswered(COULD_NOT_ASK))
        }
    }

    private fun finish(id: Int) {
        waiting.remove(id)
        _pending.update { list -> list.filterNot { it.id == id } }
        // Only a request still in the shade has a notification to take down.
        if (notified.remove(id)) NotificationManagerCompat.from(context).cancel(NOTIFICATION_TAG, id)
    }

    private fun canNotify(): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        ensureChannel()
        // The user can block just this channel; notify() would then drop it silently.
        val channel = context.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL_ID)
        return channel != null && channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun postNotification(item: PendingConfirmation): Boolean {
        if (!canNotify()) return false
        val openApp = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val open = PendingIntent.getActivity(
            context,
            item.id,
            openApp,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        // Approval is for the phone's owner, not whoever picks it up. Android 12+ can require an
        // unlock for a notification button; older versions can't, so there the button opens the
        // app (which needs an unlock) and the user answers in the dialog.
        // A cut value can't be judged from the shade: Allow opens the dialog, which shows it all.
        val secure = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !item.clipped
        val allowAction = if (secure) {
            NotificationCompat.Action.Builder(0, Strings.get(R.string.approval_action_allow), ConfirmationReceiver.pendingIntent(context, item.id, allow = true, session))
                .setAuthenticationRequired(true)
                .build()
        } else {
            NotificationCompat.Action.Builder(0, Strings.get(R.string.approval_action_review), open).build()
        }
        // An hour of screen control is granted only in the app, where the warning is shown.
        val allowHourAction = if (secure && !item.screenControl && item.canRemember) {
            NotificationCompat.Action.Builder(
                0,
                Strings.get(R.string.approval_action_allow_hour),
                ConfirmationReceiver.pendingIntent(context, item.id, allow = true, session, ApprovalScope.OneHour),
            )
                .setAuthenticationRequired(true)
                .build()
        } else {
            null
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_server)
            .setContentTitle(item.title)
            .setSubText(item.requester)
            .setContentText(item.detail)
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(if (item.clipped) "${item.detail}\n${Strings.get(R.string.approval_open_to_read_all)}" else item.detail),
            )
            .addExtras(Bundle().apply { putBoolean(OwnNotifications.EXTRA_CLIENT_TEXT, true) })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setContentIntent(open)
            // A group of its own: bundled with other notifications it could go unseen until it runs out.
            .setGroup("$NOTIFICATION_TAG:${item.id}")
            .setAutoCancel(false)
            .setOngoing(true)
            .setTimeoutAfter(timeoutMs)
            // On the lock screen show only that something waits, not what.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(
                NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_stat_server)
                    .setContentTitle(Strings.get(R.string.approval_public_title))
                    .setContentText(Strings.get(R.string.approval_public_text))
                    .build(),
            )
            .addAction(0, Strings.get(R.string.approval_action_deny), ConfirmationReceiver.pendingIntent(context, item.id, allow = false, session))
            .apply { if (allowHourAction != null) addAction(allowHourAction) }
            .addAction(allowAction)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_TAG, item.id, notification)
            notified += item.id
            true
        } catch (_: SecurityException) {
            false
        }
    }

    private fun ensureChannel() {
        context.nameNotificationChannel(
            CHANNEL_ID,
            R.string.approval_channel_name,
            R.string.approval_channel_description,
            NotificationManager.IMPORTANCE_HIGH,
        )
    }

    /** How long a request waits for an answer, for progress displays. */
    val timeout: Long get() = timeoutMs

    companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L

        /** `tool_call_declined` details for calls the user never got to answer. */
        const val COULD_NOT_ASK = "Couldn't ask on the phone: the app isn't open and approval notifications are off. It did not run."
        const val BLOCKED_WHILE_PENDING = "Screen control is blocked while an approval or a question is waiting on the phone. It did not run."

        /**
         * Tools that act on whatever is on screen or in the notification shade, which includes
         * the approval dialog and notification. Refused while an approval waits ([confirm]).
         */
        val UI_DRIVERS = setOf(
            // Screen control
            "tap", "long_press", "gesture", "global_action", "find_and_tap", "click_node",
            "long_click_node", "set_node_text", "scroll_node", "scroll_to_find",
            // Keyboard
            "type_text", "delete_text", "commit_keystroke", "set_selection", "switch_to_previous_ime",
            // Notification buttons
            "invoke_notification_action", "reply_to_notification", "dismiss_notification",
            // An overlay could cover the dialog's details
            "guide_user",
        )

        /**
         * Asked about on every call, whatever "Ask before risky actions" says, and never remembered:
         * a call rings someone and can cost money, and it can't be taken back.
         */
        val ALWAYS_ASK = setOf("make_call")
        private const val CHANNEL_ID = "droid_mcp_approvals"
        private const val NOTIFICATION_TAG = "approval"

        /** Turns a raw request into the sentence the user decides on. Pure, so it's unit-tested. */
        fun describe(id: Int, request: ToolCallRequest): PendingConfirmation {
            val who = when (val label = request.clientLabel) {
                null, "primary", "anonymous" -> Strings.get(R.string.approval_requester_any)
                else -> label
            }
            val action = request.annotations.title ?: humanize(request.toolName)
            // Every argument, one line each and sorted by name, so a client can neither push the
            // one that matters out of view nor fake extra lines with newlines inside a value.
            fun lines(value: (String) -> String) = request.arguments.entries
                .sortedBy { it.key }
                .joinToString("\n") { (k, v) -> "${humanize(oneLine(k))}: ${value(oneLine(v.toString()))}" }
                .ifEmpty { Strings.get(R.string.approval_no_details) }
            return PendingConfirmation(
                id = id,
                title = Strings.get(R.string.approval_title, action.replaceFirstChar { it.lowercase() }),
                requester = who,
                detail = lines(::clip),
                fullDetail = lines { it },
                toolName = request.toolName,
                clientLabel = request.clientLabel,
                screenControl = request.toolName in UI_DRIVERS,
            )
        }

        /** `send_message` -> `Send message`. */
        fun humanize(snake: String): String =
            snake.split('_').filter { it.isNotEmpty() }.joinToString(" ").replaceFirstChar { it.uppercase() }

        /** Line breaks and other control characters shown as visible escapes, never as layout. */
        internal fun oneLine(value: String): String = buildString {
            value.forEach { c ->
                when {
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c.isISOControl() || c.isInvisibleFormat() -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
            }
        }

        /**
         * Bidi overrides, zero-width and other format characters, plus line and paragraph
         * separators: they can make a phone number or command look different from what runs.
         * The zero-width joiner stays, it only glues emoji together.
         */
        private fun Char.isInvisibleFormat(): Boolean = this != '\u200D' && when (Character.getType(this).toByte()) {
            Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR -> true
            else -> false
        }

        /** Long values are cut, and the cut is stated, never silent. */
        internal fun clip(value: String): String =
            if (value.length <= MAX_VALUE_CHARS) value
            else value.take(MAX_VALUE_CHARS) + Strings.plural(
                R.plurals.approval_more_characters,
                value.length - MAX_VALUE_CHARS,
                value.length - MAX_VALUE_CHARS,
            )

        private const val MAX_VALUE_CHARS = 300
    }
}
