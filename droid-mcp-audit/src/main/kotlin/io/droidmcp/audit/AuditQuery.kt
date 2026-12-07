package io.droidmcp.audit

/**
 * Filters for [RoomAuditSink.observe]. Each null field matches everything.
 *
 * @property client only calls from this client label
 * @property tool only calls to this tool
 * @property success only successful (true) or failed (false) calls
 * @property text case-insensitive substring of the tool name, arguments or error
 */
data class AuditQuery(
    val client: String? = null,
    val tool: String? = null,
    val success: Boolean? = null,
    val text: String? = null,
)
