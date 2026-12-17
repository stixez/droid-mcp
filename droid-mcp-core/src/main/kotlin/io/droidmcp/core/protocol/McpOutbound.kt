package io.droidmcp.core.protocol

/**
 * Where notifications about a request go while it is in flight (progress). The HTTP transport
 * backs it with the request's SSE stream.
 */
internal fun interface McpOutbound {
    suspend fun send(message: String)
}
