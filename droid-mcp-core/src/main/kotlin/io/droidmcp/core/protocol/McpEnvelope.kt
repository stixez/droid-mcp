package io.droidmcp.core.protocol

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The per-request envelope of MCP 2026-07-28: there is no `initialize` handshake, so every request
 * carries its protocol version and the client's capabilities in `params._meta`. Shared by
 * [McpProtocolImpl] and the HTTP transport, which also checks it against the request headers.
 */
internal object McpEnvelope {
    const val PROTOCOL_VERSION = "io.modelcontextprotocol/protocolVersion"
    const val CLIENT_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
    const val SERVER_INFO = "io.modelcontextprotocol/serverInfo"
    const val SUBSCRIPTION_ID = "io.modelcontextprotocol/subscriptionId"

    /** JSON-RPC codes the spec reserves (`-32020` to `-32099`). */
    const val HEADER_MISMATCH = -32020
    const val UNSUPPORTED_PROTOCOL_VERSION = -32022

    /** The outcome of [read]. */
    sealed interface Check

    /** What a well-formed request declared. */
    class Request(val protocolVersion: String, val clientCapabilities: JsonObject) : Check {
        /**
         * Whether the client can answer a form-mode elicitation: `elicitation: {}` means form
         * only, otherwise it lists the modes it supports.
         */
        val formElicitation: Boolean
            get() {
                val elicitation = clientCapabilities["elicitation"] as? JsonObject ?: return false
                return elicitation.isEmpty() || elicitation["form"] is JsonObject
            }
    }

    /** A request the envelope rules reject, as a JSON-RPC error. */
    class Rejection(val code: Int, val message: String, val data: JsonElement? = null) : Check

    /** Stands in for the envelope of a request from an older client, which declares nothing per request. */
    val LEGACY = Request(protocolVersion = "", clientCapabilities = JsonObject(emptyMap()))

    /** Whether [params] name a protocol version in `_meta`, as only 2026-07-28 and later clients do. */
    fun isPresent(params: JsonObject?): Boolean =
        (params?.get("_meta") as? JsonObject)?.containsKey(PROTOCOL_VERSION) == true

    /**
     * The envelope in [params], or why it is unacceptable. [alsoSupported] are older versions the
     * transport serves through `initialize`, named next to ours when the version is refused.
     */
    fun read(params: JsonObject, alsoSupported: List<String> = emptyList()): Check {
        val meta = params["_meta"] as? JsonObject
        val version = (meta?.get(PROTOCOL_VERSION) as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return Rejection(-32602, "Invalid params: _meta must carry $PROTOCOL_VERSION")
        val capabilities = meta[CLIENT_CAPABILITIES] as? JsonObject
            ?: return Rejection(-32602, "Invalid params: _meta must carry $CLIENT_CAPABILITIES")
        if (version !in McpProtocolImpl.SUPPORTED_PROTOCOL_VERSIONS) return unsupportedVersion(version, alsoSupported)
        return Request(version, capabilities)
    }

    /** `-32022`, naming the versions this server speaks. */
    fun unsupportedVersion(requested: String?, alsoSupported: List<String> = emptyList()): Rejection =
        Rejection(UNSUPPORTED_PROTOCOL_VERSION, "Unsupported protocol version", buildJsonObject {
            putJsonArray("supported") { (McpProtocolImpl.SUPPORTED_PROTOCOL_VERSIONS + alsoSupported).forEach { add(JsonPrimitive(it)) } }
            if (requested != null) put("requested", requested)
        })
}
