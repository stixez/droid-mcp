package io.droidmcp.notification

import android.app.Notification
import android.content.Context
import android.service.notification.StatusBarNotification
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** One notification kept by [NotificationHistory]. */
data class PastNotification(
    val key: String,
    val packageName: String,
    val title: String?,
    /** The expanded text when the app gave one, cut at 2,000 characters. */
    val text: String?,
    val category: String?,
    /** When it was posted, in epoch milliseconds. */
    val postedAt: Long,
)

/**
 * The last 24 hours of notifications, dismissed ones included. Off until the host calls [start],
 * which it should do only when the user asked for it: everything other apps show gets written to
 * app-private storage, unencrypted and left out of backups. [stop] deletes it.
 *
 * Filled by [McpNotificationListenerServiceBase]. Left out: ongoing notifications and progress
 * bars, bundle summaries, the host's own, those hidden from the lock screen, and those that look
 * like they carry a one-time code. The last is a guess from the wording, so it can miss one.
 */
object NotificationHistory {

    /** How long a notification is kept. */
    const val KEEP_MILLIS = 24 * 60 * 60 * 1000L

    private const val FILE_NAME = "notification-history.jsonl"

    private class Active(val store: HistoryFile, val ownPackage: String)

    @Volatile
    private var active: Active? = null

    // The listener's callbacks run on the main thread; files are written here, in order.
    private val writer: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { task -> Thread(task, "notification-history").apply { isDaemon = true } }
    }

    val isOn: Boolean get() = active != null

    /** Starts keeping notifications, beginning with those showing now. Does nothing when already on. */
    @Synchronized
    fun start(context: Context) {
        if (active != null) return
        active = Active(HistoryFile(file(context)), context.packageName)
        recordShowing()
    }

    /** Stops and deletes everything kept. Also deletes what an earlier run left when it isn't on. */
    @Synchronized
    fun stop(context: Context) {
        val running = active
        active = null
        if (running != null) running.store.close() else file(context).delete()
    }

    /** What is kept, newest first; null while off. Reads a file the first time. */
    fun list(): List<PastNotification>? = active?.store?.list()

    /** Deletes what is past its time from storage. [list] never returns it either way. */
    fun deleteExpired() {
        active?.store?.deleteExpired()
    }

    internal fun recordShowing() {
        if (active == null) return
        val events = NotificationStore.eventSnapshot().associateBy { it.key }
        NotificationStore.snapshot().sortedBy { it.postTime }.forEach { sbn -> events[sbn.key]?.let { record(sbn, it) } }
    }

    internal fun record(sbn: StatusBarNotification, event: NotificationEvent) {
        val target = active ?: return
        if (event.isOngoing || event.packageName == target.ownPackage || isNoiseOrSecret(sbn)) return
        writer.execute {
            if (!OneTimeCodes.mayContain(event)) runCatching { target.store.add(event.toPast()) }
        }
    }

    private fun isNoiseOrSecret(sbn: StatusBarNotification): Boolean {
        val n = sbn.notification ?: return true
        return (n.flags and Notification.FLAG_GROUP_SUMMARY) != 0 ||
            n.visibility == Notification.VISIBILITY_SECRET ||
            McpNotificationListenerServiceBase.instance?.isHiddenFromLockScreen(sbn) == true ||
            (n.extras?.getInt(Notification.EXTRA_PROGRESS_MAX) ?: 0) > 0 ||
            n.extras?.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE) == true
    }

    private fun NotificationEvent.toPast() = PastNotification(
        key = key,
        packageName = packageName,
        title = title?.take(MAX_TITLE),
        text = (bigText?.takeIf { it.isNotBlank() } ?: text)?.take(MAX_TEXT),
        category = category,
        postedAt = postedAt,
    )

    private fun file(context: Context) = File(context.noBackupFilesDir, FILE_NAME)

    /** Waits for what was recorded so far to be written. */
    internal fun awaitWrites() {
        writer.submit {}.get()
    }

    private const val MAX_TITLE = 300
    private const val MAX_TEXT = 2_000
}
