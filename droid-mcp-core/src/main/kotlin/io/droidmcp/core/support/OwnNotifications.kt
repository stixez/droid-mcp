package io.droidmcp.core.support

/** What droid-mcp's modules agree on about the host app's own notifications. */
object OwnNotifications {

    /**
     * Boolean extra on a notification that shows what one client asked for, such as an approval or a
     * question. `get_active_notifications` leaves it out, so other clients don't read it.
     */
    const val EXTRA_CLIENT_TEXT: String = "io.droidmcp.client_text"
}
