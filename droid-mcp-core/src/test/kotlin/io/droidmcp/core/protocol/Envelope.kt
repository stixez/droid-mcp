package io.droidmcp.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The protocol revision the tests speak. */
const val TEST_PROTOCOL_VERSION = "2026-07-28"

/**
 * [raw] with the MCP 2026-07-28 `_meta` envelope (protocol version and [capabilities]) added to its
 * params, keeping any `_meta` keys it already has. Unparseable JSON, and params that aren't an
 * object, come back unchanged so the tests for those still see them.
 */
fun withEnvelope(raw: String, capabilities: String = "{}"): String {
    val message = runCatching { Json.parseToJsonElement(raw) }.getOrNull() as? JsonObject ?: return raw
    if ("method" !in message) return raw
    val params = when (val p = message["params"]) {
        null, is JsonNull -> JsonObject(emptyMap())
        is JsonObject -> p
        else -> return raw
    }
    val meta = params["_meta"] as? JsonObject ?: JsonObject(emptyMap())
    val newMeta = buildJsonObject {
        put("io.modelcontextprotocol/protocolVersion", TEST_PROTOCOL_VERSION)
        put("io.modelcontextprotocol/clientCapabilities", Json.parseToJsonElement(capabilities))
        meta.forEach { (k, v) -> put(k, v) }
    }
    val newParams = JsonObject(params + ("_meta" to newMeta))
    return JsonObject(message + ("params" to newParams as JsonElement)).toString()
}

/** [McpProtocol.handleMessage] with the envelope a 2026-07-28 client adds to every request. */
suspend fun McpProtocol.send(raw: String, clientLabel: String? = null, capabilities: String = "{}"): String =
    handleMessage(withEnvelope(raw, capabilities), clientLabel)
