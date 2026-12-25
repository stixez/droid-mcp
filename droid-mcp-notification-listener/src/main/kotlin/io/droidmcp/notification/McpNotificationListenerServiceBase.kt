package io.droidmcp.notification

import android.app.Notification
import android.app.NotificationManager
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Abstract NotificationListenerService that mirrors active notifications into
 * [NotificationStore], emits [NotificationEvent]s on [NotificationListenerBus]
 * when notifications post, and registers itself as the live instance for tools
 * that need to call `cancelNotification`.
 *
 * Host apps subclass this with a concrete name in their own package and
 * declare the subclass in their manifest with `BIND_NOTIFICATION_LISTENER_SERVICE`.
 *
 * Subclasses may override the lifecycle hooks but should call super.
 */
abstract class McpNotificationListenerServiceBase : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
        // Every sbn is attacker-shaped (any app can post one), so never let a
        // malformed notification throw out of a listener callback — that runs
        // on the host's main thread and would crash the host process.
        runCatching { NotificationStore.reset(runCatching { activeNotifications }.getOrNull(), ::channelImportanceFor) }
        // Whatever arrived while the listener was away and still shows.
        runCatching { NotificationHistory.recordShowing() }
        NotificationListenerBus.changed()
    }

    override fun onListenerDisconnected() {
        if (instance === this) instance = null
        NotificationStore.clear()
        NotificationListenerBus.changed()
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        // Android may destroy the service without first calling
        // onListenerDisconnected (process kill, permission revoked silently,
        // etc.). Clear the static handle so cancelByKey doesn't dispatch into
        // a dead binder.
        if (instance === this) instance = null
        NotificationStore.clear()
        NotificationListenerBus.changed()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        // Isolated so a malformed notification from any app can't crash the
        // host (this callback runs on the main thread); the store and the bus
        // are updated independently so one failing doesn't block the other.
        val event = runCatching { sbn.toEvent(channelImportanceFor(sbn)) }.getOrNull()
        runCatching { NotificationStore.put(sbn, event) }
        event?.let { runCatching { NotificationListenerBus.publish(it) } }
        event?.let { runCatching { NotificationHistory.record(sbn, it) } }
        // Ongoing ones (media, downloads, navigation, foreground services) update constantly and
        // aren't in the usual lists, so they'd only be noise for subscribers.
        if (!sbn.isOngoing) NotificationListenerBus.changed()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        runCatching { NotificationStore.remove(sbn.key) }
        runCatching { NotificationHistory.removed(sbn.key) }
        if (!sbn.isOngoing) NotificationListenerBus.changed()
    }

    /**
     * Resolves the effective importance for `sbn` from the listener's
     * [getCurrentRanking] (`Ranking.importance`, which reflects the channel's
     * user-set importance on O+). Unlike `getNotificationChannels`, this needs
     * no companion-device association. Returns `-1` when no ranking is
     * available for the key (listener disconnected, notification already gone)
     * or the importance is unspecified.
     */
    private fun channelImportanceFor(sbn: StatusBarNotification): Int {
        return runCatching {
            val rankingMap = currentRanking ?: return@runCatching null
            val ranking = Ranking()
            if (!rankingMap.getRanking(sbn.key, ranking)) return@runCatching null
            ranking.importance.takeIf { it != NotificationManager.IMPORTANCE_UNSPECIFIED }
        }.getOrNull() ?: -1
    }

    /**
     * The user or the app hides this kind of notification from the lock screen altogether. Not
     * `lockscreenVisibilityOverride`: with a lock screen that shows no notifications at all, that
     * says "secret" for every one of them.
     */
    internal fun isHiddenFromLockScreen(sbn: StatusBarNotification): Boolean = runCatching {
        val ranking = Ranking()
        currentRanking?.getRanking(sbn.key, ranking) == true &&
            ranking.channel?.lockscreenVisibility == Notification.VISIBILITY_SECRET
    }.getOrDefault(false)

    companion object {
        @Volatile
        internal var instance: McpNotificationListenerServiceBase? = null
            private set

        /**
         * Cancels the notification with the given key if a listener is currently
         * connected. Returns true on successful dispatch, false when no
         * listener is bound or the underlying binder rejected the call.
         */
        /**
         * True while a listener is connected and filling [NotificationStore]. Access can be
         * granted while the service is not (yet) bound, e.g. right after an app update, and then
         * the store is empty rather than reflecting the user's notifications.
         */
        val isConnected: Boolean get() = instance != null

        fun cancelByKey(key: String): Boolean {
            val live = instance ?: return false
            return runCatching { live.cancelNotification(key); true }.getOrElse { false }
        }
    }
}
