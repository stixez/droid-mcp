package io.droidmcp.notificationwatch

import io.droidmcp.notification.NotificationEvent

/**
 * Internal pure-data record of a registered watch. Created by
 * [WatchNotificationsTool], consumed by [WatchRegistry]. Mutable per-watch
 * state (e.g. which keys have already fired) lives in [WatchRegistry] keyed
 * by [id] so this record stays equals/hashCode-safe and replaceable.
 */
internal data class WatchSpec(
    val id: String,
    val packageName: String?,
    val senderPattern: String?,
    val keyword: String?,
    val ttlSeconds: Int,
    val fireOnUpdate: Boolean,
    val createdAt: Long,
    /** Kept until then at least, because a call waits on it. */
    val extendedTo: Long = 0L,
    /** Set when `wait_for_notification` started it, so the same client's next call can reuse it. */
    val waiter: Waiter? = null,
) {
    /** The client that waits; [label] is null in-process. */
    data class Waiter(val label: String?)

    val expiresAt: Long get() = maxOf(createdAt + ttlSeconds * 1000L, extendedTo)

    fun sameFilter(other: WatchSpec) =
        packageName == other.packageName && senderPattern == other.senderPattern && keyword == other.keyword
    fun isExpired(now: Long = System.currentTimeMillis()) = now >= expiresAt
}

internal fun WatchSpec.matches(event: NotificationEvent): Boolean {
    if (packageName != null && event.packageName != packageName) return false
    if (senderPattern != null && !containsCi(event.title, senderPattern)) return false
    if (keyword != null) {
        val haystack = listOfNotNull(event.text, event.bigText, event.tickerText, event.subText)
            .joinToString(" ")
        if (!containsCi(haystack, keyword)) return false
    }
    return true
}

private fun containsCi(haystack: String?, needle: String): Boolean =
    haystack?.contains(needle, ignoreCase = true) == true
