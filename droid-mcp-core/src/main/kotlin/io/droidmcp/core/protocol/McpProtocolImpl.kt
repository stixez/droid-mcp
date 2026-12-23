package io.droidmcp.core.protocol

import io.droidmcp.core.AuditSink
import io.droidmcp.core.ClientToolPolicy
import io.droidmcp.core.CompletionContext
import io.droidmcp.core.DROID_MCP_VERSION
import io.droidmcp.core.ElicitationResult
import io.droidmcp.core.ElicitationSink
import io.droidmcp.core.McpPrompt
import io.droidmcp.core.McpResource
import io.droidmcp.core.McpTool
import io.droidmcp.core.FileTransfer
import io.droidmcp.core.ProgressSink
import io.droidmcp.core.ProgressUpdate
import io.droidmcp.core.PromptRegistry
import io.droidmcp.core.ResourceContents
import io.droidmcp.core.ResourceProvider
import io.droidmcp.core.ResourceRegistry
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.TransferLink
import io.droidmcp.core.TransferOffers
import io.droidmcp.core.missingArguments
import io.droidmcp.core.runProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.CoroutineContext
import kotlinx.serialization.json.*

/**
 * The default [McpProtocol] implementation: a JSON-RPC 2.0 handler over a [ToolRegistry], speaking
 * MCP 2026-07-28. Services `server/discover`, `tools/list`, `tools/call`, `resources/list`,
 * `resources/templates/list`, `resources/read`, `prompts/list`, `prompts/get` and
 * `completion/complete`; the HTTP transport adds `subscriptions/listen`. Messages without an `id`
 * are notifications: they are accepted silently and never answered (the transport replies 202).
 * `notifications/cancelled` cancels the caller's own in-flight `tools/call` or
 * `completion/complete` with that `requestId`; the cancelled request then gets no response.
 *
 * There is no handshake and no session: every request carries its protocol version and the
 * client's capabilities in `params._meta` (`io.modelcontextprotocol/protocolVersion`,
 * `io.modelcontextprotocol/clientCapabilities`). A request without them is `-32602`; a version
 * outside [SUPPORTED_PROTOCOL_VERSIONS] is `-32022`, naming the supported ones. A legacy
 * `initialize` gets the same `-32022`, so an older client learns which version to speak. The HTTP
 * transport also serves those older clients ([LEGACY_PROTOCOL_VERSIONS]): it marks their requests
 * as legacy, and they get `initialize` and `ping` but no elicitation and no change notifications.
 *
 * Every result carries `resultType` and the server's identity in
 * `_meta["io.modelcontextprotocol/serverInfo"]`; lists, `resources/read` and `server/discover` also
 * carry `ttlMs` and `cacheScope` (always `private`: what a client sees depends on its token).
 *
 * A tool that calls [elicit][io.droidmcp.core.elicit] while the client declared form elicitation
 * gets a multi round-trip request: the `tools/call` answers `resultType: "input_required"` with the
 * question and an opaque `requestState`, the tool stays suspended on the phone, and the client's
 * retry (same name and arguments, plus `inputResponses` and that `requestState`) resumes it. A
 * `requestState` is random, works once, only for the client it was issued to, and lapses when
 * the tool's timeout ends it ([ToolRegistry.toolTimeoutMs]) or after [INPUT_WAIT_MS], whichever
 * comes first; the tool then sees a cancel and stops.
 *
 * Errors follow JSON-RPC 2.0: `-32700` only for unparseable JSON, `-32600` for a structurally
 * invalid request (non-object, batch array, wrong `jsonrpc`, missing `method`), `-32601` for an
 * unknown method, `-32602` for malformed params and unknown resources (keeping the request `id`),
 * and `-32603` for an unexpected internal failure. Error responses always carry `id` (`null` when
 * unknown). The handler never throws back to the transport.
 *
 * Honours [readOnly] mode (filters `tools/list` to read-only tools and rejects mutating
 * `tools/call`s with an `isError` content payload) and emits a [ToolCallAudit] to [auditSink]
 * after every call, every `resources/read` (tool name `resources/read`) and every tool a
 * completion reads through (tool name `completion/complete`) — a failing sink is
 * swallowed so it can never break a call. A resource provider is visible only while its
 * [ResourceProvider.requiredTools][io.droidmcp.core.ResourceProvider.requiredTools] are, so tool
 * gating and read-only mode apply to the same data served as resources.
 *
 * @property registry Source of registered tools and the executor for `tools/call`.
 * @property serverName Server name reported in `serverInfo`.
 * @property serverVersion Server version reported in `serverInfo`; defaults to [DROID_MCP_VERSION].
 * @property readOnly When true, only [ToolAnnotations.readOnlyHint] tools are visible/callable.
 * @property auditSink Optional hook invoked once per `tools/call` with timing and outcome; null disables auditing.
 * @property resources Resource providers served by the `resources/...` methods.
 * @property prompts Prompts served by the `prompts/...` methods; a prompt is listed only while its
 *   [McpPrompt.requiredTools] are all visible.
 * @property notifiesListChanged Whether the transport delivers list changes and resource updates
 *   on `subscriptions/listen` (advertised as `listChanged` and `subscribe` in the capabilities).
 * @property clientPolicy Which tools each client may see and call; null allows every client
 *   everything. Not applied to requests without a client label (in-process).
 */
class McpProtocolImpl(
    private val registry: ToolRegistry,
    private val serverName: String = "droid-mcp",
    private val serverVersion: String = DROID_MCP_VERSION,
    private val readOnly: Boolean = false,
    private val auditSink: AuditSink? = null,
    private val resources: ResourceRegistry = ResourceRegistry(),
    private val prompts: PromptRegistry = PromptRegistry(),
    private val notifiesListChanged: Boolean = false,
    private val clientPolicy: ClientToolPolicy? = null,
) : McpProtocol {

    /** The constructor before [clientPolicy] was added, kept for binary compatibility. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        registry: ToolRegistry,
        serverName: String = "droid-mcp",
        serverVersion: String = DROID_MCP_VERSION,
        readOnly: Boolean = false,
        auditSink: AuditSink? = null,
        resources: ResourceRegistry = ResourceRegistry(),
        prompts: PromptRegistry = PromptRegistry(),
        notifiesListChanged: Boolean = false,
    ) : this(registry, serverName, serverVersion, readOnly, auditSink, resources, prompts, notifiesListChanged, null)

    /** Tools [clientLabel] can see: enabled, read-only in read-only mode, and allowed by [clientPolicy]. */
    private fun visibleTools(clientLabel: String?): List<McpTool> =
        registry.listEnabledTools().filter { servesTo(clientLabel, it) }

    /** Read-only in read-only mode, and allowed by [clientPolicy]. */
    private fun servesTo(clientLabel: String?, tool: McpTool): Boolean =
        (!readOnly || tool.annotations.readOnlyHint) && allowedFor(clientLabel, tool)

    /** Whether [clientLabel] can use every one of [toolNames] now. */
    internal fun canUse(clientLabel: String?, toolNames: Set<String>): Boolean =
        toolNames.all { name -> registry.isEnabled(name) && registry.getTool(name)?.let { servesTo(clientLabel, it) } == true }

    /** Audits a finished transfer on an address made by [offerTransfer][io.droidmcp.core.offerTransfer]. */
    internal fun auditTransfer(name: String, clientLabel: String?, arguments: Map<String, Any>, error: String?, durationMs: Long) =
        recordAudit(
            name, clientLabel, ToolSchemas.toJsonElement(arguments).toString(),
            if (error == null) ToolResult.success(emptyMap()) else ToolResult.error(error), durationMs,
        )

    private fun allowedFor(clientLabel: String?, tool: McpTool): Boolean {
        val policy = clientPolicy ?: return true
        if (clientLabel == null) return true
        // A policy that throws must not open anything up.
        return runCatching { policy.allows(clientLabel, tool) }.getOrDefault(false)
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** `_meta` with this server's identity, added to every result. */
    private val serverInfoMeta: JsonObject = buildJsonObject {
        putJsonObject(McpEnvelope.SERVER_INFO) {
            put("name", serverName)
            put("version", serverVersion)
        }
    }

    /**
     * Running `tools/call`s and completions keyed by (client, JSON request id), so
     * `notifications/cancelled` can stop the right one, and only the caller's own. Two computers
     * sharing a token can use the same id at once; a key held by more than one call is ambiguous
     * and cancels nothing (over HTTP, closing the stream still cancels each one).
     */
    private val inFlight = ConcurrentHashMap<Pair<String?, String>, List<Job>>()

    private fun trackInFlight(key: Pair<String?, String>, job: Job) {
        inFlight.merge(key, listOf(job)) { old, new -> old + new }
    }

    private fun untrackInFlight(key: Pair<String?, String>, job: Job) {
        inFlight.computeIfPresent(key) { _, jobs -> (jobs - job).ifEmpty { null } }
    }

    private fun cancelInFlight(key: Pair<String?, String>) {
        inFlight[key]?.singleOrNull()?.cancel(CancellationException("Cancelled by client"))
    }

    /**
     * Where tool calls run. Not the request's own scope: a call waiting for the user's input
     * outlives the request that started it, and the client's retry picks it up.
     */
    private val callScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Tool calls waiting for the client's input, by the `requestState` handed out for them. */
    private val waiting = ConcurrentHashMap<String, WaitingCall>()

    override suspend fun handleMessage(jsonRequest: String): String =
        handleMessage(jsonRequest, clientLabel = null)

    override suspend fun handleMessage(jsonRequest: String, clientLabel: String?): String =
        handleMessage(jsonRequest, clientLabel, outbound = null)

    /**
     * Full form used by the HTTP transport. [outbound] carries progress notifications for a
     * `tools/call` while it runs; with a null [outbound] progress is off.
     */
    internal suspend fun handleMessage(jsonRequest: String, clientLabel: String?, outbound: McpOutbound?): String {
        val element = try {
            json.parseToJsonElement(jsonRequest)
        } catch (_: Exception) {
            return jsonRpcError(null, -32700, "Parse error")
        }
        return handleParsed(element, clientLabel, outbound)
    }

    /**
     * As [handleMessage], for a body the transport already parsed (it needs `method` first).
     * [clientStillValid] says whether the token that authenticated this request still works; a
     * tool's question is only parked for the client while it does. [legacy] serves the request to a
     * client from before 2026-07-28: `initialize` and `ping` work, no envelope is needed, and tools
     * can't ask the user anything ([elicit][io.droidmcp.core.elicit] returns null). [offerTransfer]
     * makes the addresses tools hand out with [offerTransfer][io.droidmcp.core.offerTransfer].
     */
    internal suspend fun handleParsed(
        element: JsonElement,
        clientLabel: String?,
        outbound: McpOutbound?,
        clientStillValid: () -> Boolean = { true },
        legacy: Boolean = false,
        offerTransfer: ((toolName: String, transfer: FileTransfer) -> TransferLink)? = null,
    ): String {
        if (element is JsonArray) {
            return jsonRpcError(null, -32600, "Batch requests are not supported")
        }
        val request = element as? JsonObject
            ?: return jsonRpcError(null, -32600, "Invalid Request: expected a JSON object")

        // A JSON-RPC id must be a string, number, or null; anything else is invalid.
        val rawId = request["id"]
        val id = rawId?.takeIf { it is JsonPrimitive }
        if (rawId != null && id == null) {
            return jsonRpcError(null, -32600, "Invalid Request: id must be a string or number")
        }
        if ((request["jsonrpc"] as? JsonPrimitive)?.contentOrNull != "2.0") {
            return if (id == null) "" else jsonRpcError(id, -32600, "Invalid Request: jsonrpc must be \"2.0\"")
        }
        // This server sends clients no requests, so a message without a method is never valid.
        val method = (request["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return jsonRpcError(id, -32600, "Invalid Request: missing method")

        // Notifications (no id) must never be answered. notifications/cancelled stops the named
        // in-flight request; unknown ones are ignored.
        if (rawId == null) {
            if (method == "notifications/cancelled") {
                val requestId = ((request["params"] as? JsonObject)?.get("requestId") as? JsonPrimitive)
                requestId?.let { cancelInFlight(clientLabel to it.toString()) }
            }
            return ""
        }

        val params = when (val rawParams = request["params"]) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> rawParams
            else -> return jsonRpcError(id, -32602, "Invalid params: expected an object")
        }

        val envelope = if (legacy) {
            when (method) {
                "initialize" -> return handleInitialize(id, params)
                "ping" -> return jsonRpcResponse(id, JsonObject(emptyMap()))
                "server/discover" -> return jsonRpcError(id, -32601, "Method not found: $method")
            }
            McpEnvelope.LEGACY
        } else {
            // A client from before 2026-07-28 opens with initialize; the error names the versions we speak.
            if (method == "initialize") {
                return rejection(id, McpEnvelope.unsupportedVersion((params["protocolVersion"] as? JsonPrimitive)?.contentOrNull))
            }
            when (val check = McpEnvelope.read(params)) {
                is McpEnvelope.Rejection -> return rejection(id, check)
                is McpEnvelope.Request -> check
            }
        }

        return try {
            when (method) {
                "server/discover" -> handleDiscover(id)
                "tools/list" -> handleToolsList(id, clientLabel)
                "tools/call" -> handleToolsCall(id, params, clientLabel, envelope, outbound, clientStillValid, offerTransfer)
                "resources/list" -> handleResourcesList(id, params, clientLabel)
                "resources/templates/list" -> handleResourceTemplatesList(id, clientLabel)
                "resources/read" -> handleResourcesRead(id, params, clientLabel)
                "prompts/list" -> handlePromptsList(id, clientLabel)
                "prompts/get" -> handlePromptsGet(id, params, clientLabel)
                "completion/complete" -> handleComplete(id, params, clientLabel)
                else -> jsonRpcError(id, -32601, "Method not found: $method")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: InvalidParamsException) {
            jsonRpcError(id, -32602, "Invalid params: ${e.message}")
        } catch (e: ResourceNotFoundException) {
            // -32002 until 2026-07-28.
            jsonRpcError(id, if (legacy) -32002 else -32602, "Resource not found", buildJsonObject { put("uri", e.uri) })
        } catch (_: Exception) {
            jsonRpcError(id, -32603, "Internal error")
        }
    }

    private fun rejection(id: JsonElement?, rejection: McpEnvelope.Rejection): String =
        jsonRpcError(id, rejection.code, rejection.message, rejection.data)

    /**
     * The handshake of an older client: agrees on its version when it is one of
     * [LEGACY_PROTOCOL_VERSIONS], else offers the newest of them. Nothing is remembered, since each
     * later request stands alone. Change notifications need a server stream these clients
     * don't get, so none are advertised.
     */
    private fun handleInitialize(id: JsonElement?, params: JsonObject): String {
        val requested = (params["protocolVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return jsonRpcError(id, -32602, "Invalid params: missing or non-string protocolVersion")
        return jsonRpcResponse(id, buildJsonObject {
            put("protocolVersion", requested.takeIf { it in LEGACY_PROTOCOL_VERSIONS } ?: LEGACY_PROTOCOL_VERSIONS.first())
            putJsonObject("capabilities") {
                putJsonObject("tools") { put("listChanged", false) }
                putJsonObject("resources") {
                    put("subscribe", false)
                    put("listChanged", false)
                }
                putJsonObject("prompts") { put("listChanged", false) }
                putJsonObject("completions") {}
            }
            putJsonObject("serverInfo") {
                put("name", serverName)
                put("version", serverVersion)
            }
        })
    }

    private fun handleDiscover(id: JsonElement?): String =
        complete(id, LIST_TTL_MS) {
            putJsonArray("supportedVersions") { SUPPORTED_PROTOCOL_VERSIONS.forEach { add(JsonPrimitive(it)) } }
            putJsonObject("capabilities") {
                putJsonObject("tools") { put("listChanged", notifiesListChanged) }
                putJsonObject("resources") {
                    put("subscribe", notifiesListChanged)
                    put("listChanged", notifiesListChanged)
                }
                putJsonObject("prompts") { put("listChanged", notifiesListChanged) }
                putJsonObject("completions") {}
            }
        }

    private fun handleToolsList(id: JsonElement?, clientLabel: String?): String =
        complete(id, LIST_TTL_MS) {
            putJsonArray("tools") {
                // Same order every time, so a cached list and a fresh one compare equal.
                visibleTools(clientLabel).sortedBy { it.name }.forEach { tool ->
                    addJsonObject {
                        put("name", tool.name)
                        tool.annotations.title?.let { put("title", it) }
                        put("description", tool.description)
                        put("inputSchema", ToolSchemas.inputSchema(tool))
                        tool.outputSchema?.let { put("outputSchema", ToolSchemas.toJsonElement(it)) }
                        ToolSchemas.annotations(tool.annotations)?.let { put("annotations", it) }
                    }
                }
            }
        }

    private fun visibleToolNames(clientLabel: String?): Set<String> = visibleTools(clientLabel).mapTo(HashSet()) { it.name }

    /**
     * Listings that span several pages, keyed by `<client>|<snapshot id>`, so later pages come from
     * the same listing instead of re-querying every provider (and can't shift between pages). The
     * client scopes a cursor to whoever got it. Each page drops entries whose provider has since
     * been hidden, so gating applies mid-pagination. LRU-bounded; an evicted snapshot falls back
     * to a fresh listing.
     */
    private val listSnapshots: MutableMap<String, List<Pair<ResourceProvider, McpResource>>> = Collections.synchronizedMap(
        object : LinkedHashMap<String, List<Pair<ResourceProvider, McpResource>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, List<Pair<ResourceProvider, McpResource>>>?) =
                size > MAX_LIST_SNAPSHOTS
        }
    )

    private suspend fun handleResourcesList(id: JsonElement?, params: JsonObject, clientLabel: String?): String {
        val (snapshotId, offset) = parseCursor(params)
        val visibleTools = visibleToolNames(clientLabel)
        val snapshot = snapshotId?.let { listSnapshots["$clientLabel|$it"] }
        val listing = snapshot ?: resources.listVisible(visibleTools, registry.toolTimeoutMs)
        if (offset > listing.size) throw InvalidParamsException("cursor is out of range")
        val more = offset + PAGE_SIZE < listing.size
        val nextId = when {
            !more -> null
            snapshot != null -> snapshotId
            else -> UUID.randomUUID().toString().also { listSnapshots["$clientLabel|$it"] = listing }
        }
        val stillVisible = resources.visibleProviders(visibleTools).toSet()
        val page = listing.subList(offset, minOf(offset + PAGE_SIZE, listing.size))
            .filter { (provider, _) -> provider in stillVisible }
            .map { it.second }
        return complete(id, LIST_TTL_MS) {
            putJsonArray("resources") {
                page.forEach { r ->
                    addJsonObject {
                        put("uri", r.uri)
                        put("name", r.name)
                        r.title?.let { put("title", it) }
                        r.description?.let { put("description", it) }
                        r.mimeType?.let { put("mimeType", it) }
                        r.size?.let { put("size", it) }
                    }
                }
            }
            if (nextId != null) put("nextCursor", "$nextId:${offset + PAGE_SIZE}")
        }
    }

    /** What a `subscriptions/listen` stream carries, as the server agreed to it. */
    internal class SubscriptionFilter(
        val toolsListChanged: Boolean,
        val promptsListChanged: Boolean,
        val resourcesListChanged: Boolean,
        val resourceUris: Set<String>,
    )

    /** The outcome of [openSubscription]. */
    internal sealed interface Listen {
        /** Stream [acknowledgement] first, then the notifications [filter] allows. */
        class Open(val subscriptionId: JsonElement, val filter: SubscriptionFilter, val acknowledgement: String) : Listen

        /** Answer with [response] instead of a stream. */
        class Refused(val response: String) : Listen
    }

    /**
     * Opens a `subscriptions/listen` for [clientLabel] from its parsed request. The subscription
     * id is the request's id. The server honours the list-change flags as asked and, of the first
     * [MAX_SUBSCRIPTIONS] distinct resource URIs, those this client can read now; the
     * acknowledgement says which.
     */
    internal fun openSubscription(request: JsonObject, clientLabel: String?): Listen {
        val id = request["id"] as? JsonPrimitive
        if (id == null || id is JsonNull) return Listen.Refused(jsonRpcError(null, -32600, "Invalid Request: subscriptions/listen needs an id"))
        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        when (val check = McpEnvelope.read(params)) {
            is McpEnvelope.Rejection -> return Listen.Refused(rejection(id, check))
            is McpEnvelope.Request -> Unit
        }
        if (!notifiesListChanged) return Listen.Refused(jsonRpcError(id, -32601, "Method not found: subscriptions/listen"))
        val requested = when (val raw = params["notifications"]) {
            null, is JsonNull -> JsonObject(emptyMap())
            is JsonObject -> raw
            else -> return Listen.Refused(jsonRpcError(id, -32602, "Invalid params: notifications must be an object"))
        }
        fun flag(name: String): Boolean? = when (val v = requested[name]) {
            null, is JsonNull -> false
            is JsonPrimitive -> v.booleanOrNull
            else -> null
        }
        val tools = flag("toolsListChanged")
        val promptsFlag = flag("promptsListChanged")
        val resourcesFlag = flag("resourcesListChanged")
        if (tools == null || promptsFlag == null || resourcesFlag == null) {
            return Listen.Refused(jsonRpcError(id, -32602, "Invalid params: list-change flags must be booleans"))
        }
        val uris = when (val raw = requested["resourceSubscriptions"]) {
            null, is JsonNull -> emptyList()
            is JsonArray -> raw.map {
                (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content
                    ?: return Listen.Refused(jsonRpcError(id, -32602, "Invalid params: resourceSubscriptions must be strings"))
            }
            else -> return Listen.Refused(jsonRpcError(id, -32602, "Invalid params: resourceSubscriptions must be an array"))
        }
        // Only the first MAX_SUBSCRIPTIONS distinct URIs are considered, so a huge list costs nothing extra.
        val visible = visibleToolNames(clientLabel)
        val readable = uris.asSequence().distinct().take(MAX_SUBSCRIPTIONS)
            .filter { resources.providerFor(it, visible) != null }
            .toSet()
        val filter = SubscriptionFilter(tools, promptsFlag, resourcesFlag, readable)
        val acknowledgement = notification("notifications/subscriptions/acknowledged", id) {
            putJsonObject("notifications") {
                if (filter.toolsListChanged) put("toolsListChanged", true)
                if (filter.promptsListChanged) put("promptsListChanged", true)
                if (filter.resourcesListChanged) put("resourcesListChanged", true)
                if (filter.resourceUris.isNotEmpty()) putJsonArray("resourceSubscriptions") { filter.resourceUris.forEach { add(JsonPrimitive(it)) } }
            }
        }
        return Listen.Open(id, filter, acknowledgement)
    }

    /** Whether [clientLabel] can read [uri] now (its provider is visible to it). */
    internal fun canRead(clientLabel: String?, uri: String): Boolean =
        resources.providerFor(uri, visibleToolNames(clientLabel)) != null

    /** A `notifications/<kind>/list_changed` for the subscription [subscriptionId]. */
    internal fun listChangedNotification(kind: ListKind, subscriptionId: JsonElement): String =
        notification("notifications/${kind.wireName}/list_changed", subscriptionId) {}

    /** A `notifications/resources/updated` for [uri] on the subscription [subscriptionId]. */
    internal fun resourceUpdatedNotification(uri: String, subscriptionId: JsonElement): String =
        notification("notifications/resources/updated", subscriptionId) { put("uri", uri) }

    /** The response that ends the subscription [subscriptionId] when the server closes it. */
    internal fun subscriptionEnded(subscriptionId: JsonElement): String =
        jsonRpcResponse(subscriptionId, buildJsonObject {
            put("resultType", "complete")
            putJsonObject("_meta") {
                put(McpEnvelope.SUBSCRIPTION_ID, subscriptionId)
                serverInfoMeta.forEach { (k, v) -> put(k, v) }
            }
        })

    private fun notification(method: String, subscriptionId: JsonElement, params: JsonObjectBuilder.() -> Unit): String =
        Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            putJsonObject("params") {
                putJsonObject("_meta") { put(McpEnvelope.SUBSCRIPTION_ID, subscriptionId) }
                params()
            }
        })

    /** Which catalogue changed, for [listChangedNotification]. */
    internal enum class ListKind(val wireName: String) { TOOLS("tools"), RESOURCES("resources"), PROMPTS("prompts") }

    private fun handleResourceTemplatesList(id: JsonElement?, clientLabel: String?): String =
        complete(id, LIST_TTL_MS) {
            putJsonArray("resourceTemplates") {
                resources.visibleProviders(visibleToolNames(clientLabel)).flatMap { it.templates }.forEach { t ->
                    addJsonObject {
                        put("uriTemplate", t.uriTemplate)
                        put("name", t.name)
                        t.title?.let { put("title", it) }
                        t.description?.let { put("description", it) }
                        t.mimeType?.let { put("mimeType", it) }
                    }
                }
            }
        }

    private suspend fun handleResourcesRead(id: JsonElement?, params: JsonObject, clientLabel: String?): String {
        val uri = (params["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("missing or non-string uri")
        val startedAt = System.nanoTime()
        val argumentsJson = buildJsonObject { put("uri", uri) }.toString()
        fun audit(result: ToolResult) =
            recordAudit(RESOURCES_READ, clientLabel, argumentsJson, result, (System.nanoTime() - startedAt) / 1_000_000)

        val provider = resources.providerFor(uri, visibleToolNames(clientLabel))
        // The same data through a tool would go through the host's confirmer, so a read does too.
        provider?.let { registry.confirmAccess(it.requiredTools, mapOf("uri" to uri), clientLabel) }?.let { declined ->
            audit(declined)
            return jsonRpcError(id, REQUEST_DECLINED, declined.errorMessage ?: "Resource read declined")
        }
        // Approving can take a minute; the resource may have been switched off, or taken from this client, meanwhile.
        if (provider != null && resources.providerFor(uri, visibleToolNames(clientLabel)) !== provider) {
            audit(ToolResult.error("resource_not_found", uri))
            return jsonRpcError(id, REQUEST_DECLINED, "The resource is no longer available to this client")
        }
        val outcome = provider?.let { onIo { it.read(uri) } }
        if (provider != null && outcome == null) {
            audit(ToolResult.error("resource_timeout", uri))
            return jsonRpcError(id, -32603, "Resource read timed out")
        }
        // A provider that throws broke its contract; treat it like an unreadable resource.
        val contents = outcome?.getOrNull()?.takeIf { it.isNotEmpty() }
        if (contents == null) {
            audit(ToolResult.error("resource_not_found", uri))
            throw ResourceNotFoundException(uri)
        }
        audit(ToolResult.success(mapOf("uri" to uri)))
        // Live data (notifications, messages): stale as soon as it's read.
        return complete(id, cacheTtlMs = 0) {
            putJsonArray("contents") {
                contents.forEach { c ->
                    addJsonObject {
                        put("uri", c.uri)
                        c.mimeType?.let { put("mimeType", it) }
                        when (c) {
                            is ResourceContents.Text -> put("text", c.text)
                            is ResourceContents.Blob -> put("blob", c.base64)
                        }
                    }
                }
            }
        }
    }

    private fun visiblePrompts(clientLabel: String?): List<McpPrompt> = prompts.visiblePrompts(visibleToolNames(clientLabel))

    private fun handlePromptsList(id: JsonElement?, clientLabel: String?): String =
        complete(id, LIST_TTL_MS) {
            putJsonArray("prompts") {
                visiblePrompts(clientLabel).forEach { prompt ->
                    addJsonObject {
                        put("name", prompt.name)
                        prompt.title?.let { put("title", it) }
                        put("description", prompt.description)
                        putJsonArray("arguments") {
                            prompt.arguments.forEach { arg ->
                                addJsonObject {
                                    put("name", arg.name)
                                    put("description", arg.description)
                                    put("required", arg.required)
                                }
                            }
                        }
                    }
                }
            }
        }

    private suspend fun handlePromptsGet(id: JsonElement?, params: JsonObject, clientLabel: String?): String {
        val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("missing or non-string prompt name")
        val prompt = visiblePrompts(clientLabel).firstOrNull { it.name == name }
            ?: throw InvalidParamsException("unknown prompt '$name'")
        val arguments = when (val raw = params["arguments"]) {
            null, is JsonNull -> emptyMap()
            is JsonObject -> raw.mapValues { (key, value) ->
                (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw InvalidParamsException("argument '$key' must be a string")
            }
            else -> throw InvalidParamsException("arguments must be an object")
        }
        val missing = prompt.missingArguments(arguments)
        if (missing.isNotEmpty()) throw InvalidParamsException("missing required argument(s): ${missing.joinToString()}")
        val result = try {
            prompt.render(arguments)
        } catch (e: IllegalArgumentException) {
            throw InvalidParamsException(e.message ?: "invalid arguments")
        }
        return complete(id) {
            result.description?.let { put("description", it) }
            putJsonArray("messages") {
                result.messages.forEach { message ->
                    addJsonObject {
                        put("role", message.role.wireName)
                        putJsonObject("content") {
                            put("type", "text")
                            put("text", message.text)
                        }
                    }
                }
            }
        }
    }

    /**
     * `completion/complete` for a prompt argument (`ref/prompt`) or a resource-template variable
     * (`ref/resource`, whose `uri` is the template). An unknown prompt or template is `-32602`;
     * an unknown argument, or a completer that fails or outlasts [COMPLETION_TIMEOUT_MS], just
     * yields no values. Clients send one per keystroke, so `notifications/cancelled` stops a
     * superseded one like a `tools/call` (and it gets no response).
     */
    private suspend fun handleComplete(id: JsonElement?, params: JsonObject, clientLabel: String?): String {
        val ref = params["ref"] as? JsonObject ?: throw InvalidParamsException("missing ref")
        val argument = params["argument"] as? JsonObject ?: throw InvalidParamsException("missing argument")
        val argName = (argument["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("missing or non-string argument name")
        val value = (argument["value"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val filled = ((params["context"] as? JsonObject)?.get("arguments") as? JsonObject)
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.takeIf { it.isString }?.let { k to it.content } }
            ?.toMap()
            .orEmpty()
        val context = CompletionContext(filled) { name, toolParams -> completionToolCall(name, toolParams, clientLabel) }

        val completer: suspend () -> List<String> = when ((ref["type"] as? JsonPrimitive)?.contentOrNull) {
            "ref/prompt" -> {
                val name = (ref["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw InvalidParamsException("missing or non-string prompt name")
                val prompt = visiblePrompts(clientLabel).firstOrNull { it.name == name }
                    ?: throw InvalidParamsException("unknown prompt '$name'")
                val run: suspend () -> List<String> = { prompt.complete(argName, value, context) }
                run
            }
            "ref/resource" -> {
                val template = (ref["uri"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw InvalidParamsException("missing or non-string uri")
                val provider = resources.visibleProviders(visibleToolNames(clientLabel))
                    .firstOrNull { p -> p.templates.any { it.uriTemplate == template } }
                    ?: throw InvalidParamsException("unknown resource template '$template'")
                val run: suspend () -> List<String> = { provider.complete(template, argName, value, context) }
                run
            }
            else -> throw InvalidParamsException("ref.type must be ref/prompt or ref/resource")
        }
        val key = clientLabel to id.toString()
        val outcome = try {
            coroutineScope {
                val call = async { runProvider(minOf(registry.toolTimeoutMs, COMPLETION_TIMEOUT_MS), completer) }
                trackInFlight(key, call)
                try {
                    call.await()
                } finally {
                    untrackInFlight(key, call)
                }
            }
        } catch (e: CancellationException) {
            // Rethrow if this handler itself was cancelled; otherwise the client cancelled it.
            currentCoroutineContext().ensureActive()
            return ""
        }
        val values = outcome?.getOrNull().orEmpty().distinct()
        return complete(id) {
            putJsonObject("completion") {
                putJsonArray("values") { values.take(MAX_COMPLETIONS).forEach { add(it) } }
                put("total", values.size)
                put("hasMore", values.size > MAX_COMPLETIONS)
            }
        }
    }

    /** [CompletionContext.callTool]: only visible, read-only tools that need no confirmation. */
    private suspend fun completionToolCall(name: String, params: Map<String, Any>, clientLabel: String?): ToolResult? {
        val tool = visibleTools(clientLabel).firstOrNull { it.name == name } ?: return null
        if (!tool.annotations.readOnlyHint || registry.needsConfirmation(tool, clientLabel)) return null
        val startedAt = System.nanoTime()
        val argumentsJson = buildJsonObject {
            put("tool", name)
            put("arguments", ToolSchemas.toJsonElement(params))
        }.toString()
        val result = try {
            registry.executeTool(name, params, clientLabel) { servesTo(clientLabel, it) }
        } catch (e: CancellationException) {
            // The tool may already have read data, so a cut-short completion is still audited.
            recordAudit(COMPLETION_COMPLETE, clientLabel, argumentsJson, ToolResult.error("cancelled", "completion cancelled"), (System.nanoTime() - startedAt) / 1_000_000)
            throw e
        }
        recordAudit(COMPLETION_COMPLETE, clientLabel, argumentsJson, result, (System.nanoTime() - startedAt) / 1_000_000)
        return result
    }

    /** Pagination cursor `<snapshot id>:<offset>`, opaque to clients; no cursor is the first page. */
    private fun parseCursor(params: JsonObject): Pair<String?, Int> {
        val cursor = params["cursor"]
        if (cursor == null || cursor is JsonNull) return null to 0
        val raw = (cursor as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("invalid cursor")
        val id = raw.substringBeforeLast(':', "").takeIf { it.isNotEmpty() }
        val offset = raw.substringAfterLast(':').toIntOrNull()?.takeIf { it >= 0 }
            ?: throw InvalidParamsException("invalid cursor")
        return id to offset
    }

    /** Provider code, bounded like a tool call; see [runProvider]. */
    private suspend fun <T> onIo(block: suspend () -> T): Result<T>? = runProvider(registry.toolTimeoutMs, block)

    /** A question a running tool asked through [elicit][io.droidmcp.core.elicit]; null answer means cancel. */
    private class InputRequest(val message: String, val schema: Map<String, Any>) {
        val answer = CompletableDeferred<JsonObject?>()
    }

    /**
     * One `tools/call`, which may span several requests when the tool asks the user for input.
     * [progress] routes [reportProgress][io.droidmcp.core.reportProgress] to whichever request is
     * serving the call now.
     */
    private class ToolCall(
        val clientLabel: String?,
        val toolName: String,
        val arguments: JsonObject,
        val argumentsJson: String?,
        val clientStillValid: () -> Boolean,
        val startedAt: Long = System.nanoTime(),
    ) {
        lateinit var job: Deferred<ToolResult>
        val questions = Channel<InputRequest>(Channel.UNLIMITED)
        @Volatile var progress: (suspend (ProgressUpdate) -> Unit)? = null

        /** Set when the client stopped answering: any further question is cancelled at once. */
        @Volatile var abandoned = false

        suspend fun ask(message: String, schema: Map<String, Any>): ElicitationResult {
            if (abandoned) return ElicitationResult(ElicitationResult.Action.CANCEL)
            val question = InputRequest(message, schema)
            questions.send(question)
            val result = question.answer.await() ?: return ElicitationResult(ElicitationResult.Action.CANCEL)
            val action = when ((result["action"] as? JsonPrimitive)?.contentOrNull) {
                "accept" -> ElicitationResult.Action.ACCEPT
                "decline" -> ElicitationResult.Action.DECLINE
                else -> ElicitationResult.Action.CANCEL
            }
            val content = (result["content"] as? JsonObject)
                ?.entries?.associate { (k, v) -> k to v.toNativeValue() }
                .orEmpty()
            return ElicitationResult(action, if (action == ElicitationResult.Action.ACCEPT) content else emptyMap())
        }
    }

    /**
     * A [ToolCall] parked until the client answers [question]; [expiry] abandons it, and so does
     * the tool ending first (its timeout ran out), through [onToolEnd].
     */
    private class WaitingCall(val call: ToolCall, val question: InputRequest, val expiry: Job) {
        @Volatile var onToolEnd: DisposableHandle? = null
    }

    private suspend fun handleToolsCall(
        id: JsonElement?,
        params: JsonObject,
        clientLabel: String?,
        envelope: McpEnvelope.Request,
        outbound: McpOutbound?,
        clientStillValid: () -> Boolean,
        offerTransfer: ((toolName: String, transfer: FileTransfer) -> TransferLink)?,
    ): String {
        val toolName = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("missing or non-string tool name")
        val argumentsObject = when (val rawArguments = params["arguments"]) {
            null, is JsonNull -> null
            is JsonObject -> rawArguments
            else -> throw InvalidParamsException("arguments must be an object")
        }
        if (params["requestState"] != null) return resumeToolCall(id, params, toolName, argumentsObject, clientLabel, outbound)
        if (params["inputResponses"] != null) throw InvalidParamsException("inputResponses without requestState")
        val argumentsJson = argumentsObject?.toString()

        if (readOnly) {
            val tool = registry.getTool(toolName)
            if (tool != null && !tool.annotations.readOnlyHint) {
                val message = "Tool '$toolName' is not available in read-only mode"
                recordAudit(toolName, clientLabel, argumentsJson, ToolResult.error(message), 0)
                return complete(id, content = errorContent(message))
            }
        }
        registry.getTool(toolName)?.takeUnless { allowedFor(clientLabel, it) }?.let {
            val message = "Tool '$toolName' is not available to this client"
            recordAudit(toolName, clientLabel, argumentsJson, ToolResult.error(TOOL_NOT_ALLOWED, message), 0)
            return complete(id, content = errorContent(message))
        }
        // A JSON null value is dropped rather than kept as a null entry — tools read params via
        // `params["x"] as? Type`, which already treats a missing key the same as an explicit
        // null, and McpTool.execute's Map<String, Any> signature doesn't accept null values.
        val arguments = argumentsObject?.let { args ->
            args.entries.mapNotNull { (k, v) -> v.toNativeValue()?.let { k to it } }.toMap()
        } ?: emptyMap()

        val call = ToolCall(clientLabel, toolName, argumentsObject ?: JsonObject(emptyMap()), argumentsJson, clientStillValid)
        var context: CoroutineContext = ProgressSink { update -> call.progress?.invoke(update) }
        if (envelope.formElicitation) context += ElicitationSink { message, schema -> call.ask(message, schema) }
        if (offerTransfer != null) context += TransferOffers { offerTransfer(toolName, it) }
        call.job = callScope.async(context, start = CoroutineStart.LAZY) {
            registry.executeTool(toolName, arguments, clientLabel) { clientStillValid() && servesTo(clientLabel, it) }
        }
        return serveToolCall(call, id, params, outbound)
    }

    /**
     * A `tools/call` retry carrying the client's answer: resumes the call parked under its
     * `requestState`, which must have been issued to this client for the same tool and arguments.
     * Without an answer the question is asked again under a new `requestState`.
     */
    private suspend fun resumeToolCall(
        id: JsonElement?,
        params: JsonObject,
        toolName: String,
        arguments: JsonObject?,
        clientLabel: String?,
        outbound: McpOutbound?,
    ): String {
        val state = (params["requestState"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw InvalidParamsException("requestState must be a string")
        val parked = waiting[state]
        if (parked == null || parked.call.clientLabel != clientLabel) throw InvalidParamsException("unknown or expired requestState")
        if (parked.call.toolName != toolName || parked.call.arguments != (arguments ?: JsonObject(emptyMap()))) {
            throw InvalidParamsException("a retry must repeat the original tool name and arguments")
        }
        // One use only: a second retry with the same state finds nothing.
        if (!waiting.remove(state, parked)) throw InvalidParamsException("unknown or expired requestState")
        parked.expiry.cancel()
        parked.onToolEnd?.dispose()
        // The tool may have been disabled, or taken from this client, while it waited.
        if (visibleTools(clientLabel).none { it.name == toolName }) {
            abandon(parked)
            return complete(id, content = errorContent("Tool '$toolName' is no longer available to this client"))
        }
        val responses = params["inputResponses"] as? JsonObject
        val answer = responses?.get(INPUT_KEY) as? JsonObject
            ?: return askClient(id, parked.call, parked.question) ?: run {
                parked.question.answer.complete(null)
                serveToolCall(parked.call, id, params, outbound)
            }
        parked.question.answer.complete(answer)
        return serveToolCall(parked.call, id, params, outbound)
    }

    /**
     * Runs [call] (or keeps waiting for it) on behalf of request [id] until it finishes or asks
     * the user something. A question parks the call and answers `input_required`. Cancelling
     * this request — the client closed the stream, or sent `notifications/cancelled` — cancels
     * the call, which then gets no response.
     */
    private suspend fun serveToolCall(call: ToolCall, id: JsonElement?, params: JsonObject, outbound: McpOutbound?): String {
        val progressToken = (params["_meta"] as? JsonObject)?.get("progressToken") as? JsonPrimitive
        call.progress = if (outbound != null && progressToken != null) {
            { update -> outbound.send(progressNotification(progressToken, update)) }
        } else null
        val key = call.clientLabel to id.toString()
        trackInFlight(key, call.job)
        try {
            call.job.start()
            while (true) {
                val next: Any = select {
                    call.job.onAwait { it }
                    call.questions.onReceive { it }
                }
                if (next is InputRequest) {
                    // At capacity the question is dropped (the tool sees a cancel) and the call goes on.
                    askClient(id, call, next)?.let { return it }
                    next.answer.complete(null)
                    continue
                }
                val toolResult = next as ToolResult
                recordAudit(call.toolName, call.clientLabel, call.argumentsJson, toolResult, call.elapsedMs())
                return toolCallResponse(id, toolResult)
            }
        } catch (e: CancellationException) {
            call.job.cancel()
            // Rethrow if this handler itself was cancelled; otherwise the client cancelled the call.
            val handlerCancelled = !currentCoroutineContext().isActive
            recordAudit(call.toolName, call.clientLabel, call.argumentsJson, ToolResult.error("cancelled", "by client"), call.elapsedMs())
            if (handlerCancelled) throw e
            // JSON-RPC: a cancelled request gets no response (the HTTP transport answers 202).
            return ""
        } finally {
            call.progress = null
            untrackInFlight(key, call.job)
        }
    }

    private fun ToolCall.elapsedMs(): Long = (System.nanoTime() - startedAt) / 1_000_000

    /**
     * Parks [call] until the client answers [question] and returns the `input_required` result
     * asking it, or null when too many calls are already waiting, overall or from this client,
     * or the client's token no longer works.
     */
    private fun askClient(id: JsonElement?, call: ToolCall, question: InputRequest): String? {
        if (waiting.size >= MAX_WAITING_CALLS) return null
        if (waiting.values.count { it.call.clientLabel == call.clientLabel } >= MAX_WAITING_PER_CLIENT) return null
        val state = UUID.randomUUID().toString()
        val expiry = callScope.launch(start = CoroutineStart.LAZY) {
            delay(INPUT_WAIT_MS)
            waiting.remove(state)?.let(::abandon)
        }
        val parked = WaitingCall(call, question, expiry)
        waiting[state] = parked
        // Checked after the put: a token revoked meanwhile either sees this entry in its sweep
        // or fails this check, so a question is never parked for a dead token.
        if (!call.clientStillValid()) {
            waiting.remove(state, parked)
            return null
        }
        expiry.start()
        // The tool's own timeout can end it while it waits; then the slot is free at once.
        parked.onToolEnd = call.job.invokeOnCompletion {
            if (waiting.remove(state, parked)) {
                expiry.cancel()
                abandon(parked)
            }
        }
        return jsonRpcResponse(id, buildJsonObject {
            put("resultType", "input_required")
            putJsonObject("inputRequests") {
                putJsonObject(INPUT_KEY) {
                    put("method", "elicitation/create")
                    putJsonObject("params") {
                        put("mode", "form")
                        put("message", question.message)
                        put("requestedSchema", ToolSchemas.toJsonElement(question.schema))
                    }
                }
            }
            put("requestState", state)
            put("_meta", serverInfoMeta)
        })
    }

    /**
     * The client never came back: the tool sees a cancel (now and for any later question) and
     * winds down on its own, bounded by the tool timeout; its outcome is audited when it ends.
     */
    private fun abandon(parked: WaitingCall) {
        val call = parked.call
        call.abandoned = true
        call.job.invokeOnCompletion { cause ->
            @OptIn(ExperimentalCoroutinesApi::class)
            val result = if (cause == null) call.job.getCompleted() else ToolResult.error("cancelled", "the client never answered")
            recordAudit(call.toolName, call.clientLabel, call.argumentsJson, result, call.elapsedMs())
        }
        parked.question.answer.complete(null)
    }

    /**
     * Stop the calls waiting for input from clients [matching] their label (all, when the
     * transport stops; one, when its token is revoked or replaced); their retries get `-32602`.
     */
    internal fun abandonWaitingCalls(matching: (String?) -> Boolean = { true }) {
        waiting.entries.filter { matching(it.value.call.clientLabel) }.forEach { (state, parked) ->
            if (waiting.remove(state, parked)) {
                parked.expiry.cancel()
                abandon(parked)
            }
        }
    }

    private fun toolCallResponse(id: JsonElement?, toolResult: ToolResult): String {
        if (!toolResult.isSuccess) return complete(id, content = errorContent(toolResult.errorMessage ?: "Unknown error"))
        // Image payloads travel once, as image blocks, not also inside the JSON.
        val imageKeys = toolResult.images.mapNotNull { it.dataKey }.toSet()
        val structured = buildJsonObject {
            toolResult.data?.forEach { (k, v) -> if (k !in imageKeys) put(k, ToolSchemas.toJsonElement(v)) }
        }
        return complete(id) {
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", Json.encodeToString(JsonObject.serializer(), structured))
                }
                toolResult.images.forEach { image ->
                    addJsonObject {
                        put("type", "image")
                        put("data", image.base64)
                        put("mimeType", image.mimeType)
                    }
                }
            }
            put("structuredContent", structured)
            put("isError", false)
        }
    }

    private fun progressNotification(token: JsonPrimitive, update: ProgressUpdate): String =
        Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", "notifications/progress")
            putJsonObject("params") {
                put("progressToken", token)
                put("progress", update.progress)
                update.total?.let { put("total", it) }
                update.message?.let { put("message", it) }
            }
        })

    private fun errorContent(message: String): JsonObject = buildJsonObject {
        putJsonArray("content") {
            addJsonObject {
                put("type", "text")
                put("text", message)
            }
        }
        put("isError", true)
    }

    private fun recordAudit(
        toolName: String,
        clientLabel: String?,
        argumentsJson: String?,
        result: ToolResult,
        durationMs: Long,
    ) {
        val sink = auditSink ?: return
        try {
            sink.record(
                ToolCallAudit(
                    timestamp = System.currentTimeMillis(),
                    toolName = toolName,
                    clientLabel = clientLabel,
                    argumentsJson = argumentsJson,
                    success = result.isSuccess,
                    errorMessage = result.errorMessage,
                    durationMs = durationMs,
                )
            )
        } catch (_: Exception) {
            // A broken audit backend must never fail a tool call.
        }
    }

    /**
     * A `resultType: "complete"` response with [content]'s fields (or [build]'s) and the server's
     * identity. [cacheTtlMs] marks a cacheable result: it adds `ttlMs` and `cacheScope`, always
     * `private` since what a client sees depends on its token.
     */
    private fun complete(
        id: JsonElement?,
        cacheTtlMs: Long? = null,
        content: JsonObject? = null,
        build: JsonObjectBuilder.() -> Unit = {},
    ): String = jsonRpcResponse(id, buildJsonObject {
        put("resultType", "complete")
        content?.forEach { (k, v) -> put(k, v) }
        build()
        if (cacheTtlMs != null) {
            put("ttlMs", cacheTtlMs)
            put("cacheScope", "private")
        }
        put("_meta", serverInfoMeta)
    })

    private fun jsonRpcResponse(id: JsonElement?, result: JsonObject): String =
        Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            put("result", result)
        })

    private fun jsonRpcError(id: JsonElement?, code: Int, message: String, data: JsonElement? = null): String =
        Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
                data?.let { put("data", it) }
            }
        })

    /** Thrown by handlers for structurally bad params; mapped to a `-32602` with the request id. */
    private class InvalidParamsException(message: String) : Exception(message)

    /** Thrown when no provider can read a URI; mapped to `-32602` with the uri in `data`. */
    private class ResourceNotFoundException(val uri: String) : Exception("Resource not found: $uri")

    companion object {
        /**
         * MCP protocol revisions this server speaks, newest first. Every request names one in
         * `_meta` (and over HTTP in the `MCP-Protocol-Version` header); others get `-32022`.
         */
        val SUPPORTED_PROTOCOL_VERSIONS: List<String> = listOf("2026-07-28")

        /**
         * Older revisions, newest first, that the HTTP transport also serves to clients that open
         * with `initialize`: tools, resources, prompts and completions, without elicitation,
         * subscriptions or list-change notifications.
         */
        val LEGACY_PROTOCOL_VERSIONS: List<String> = listOf("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05")

        /** Error code recorded in the audit log for a `tools/call` the [ClientToolPolicy] refused. */
        const val TOOL_NOT_ALLOWED = "tool_not_allowed"

        /** Audit tool name recorded for `resources/read`. */
        const val RESOURCES_READ = "resources/read"

        /** Audit tool name recorded when a completion reads through a tool. */
        const val COMPLETION_COMPLETE = "completion/complete"

        /** Longest a `completion/complete` may run (capped by the tool timeout); it answers a keystroke. */
        const val COMPLETION_TIMEOUT_MS = 5_000L

        /**
         * Longest a tool waits for the client to come back with the user's answer. The tool's own
         * timeout ([ToolRegistry.toolTimeoutMs], 5 minutes by default) usually ends it sooner.
         */
        const val INPUT_WAIT_MS = 10 * 60_000L

        /** Most values one `completion/complete` reply carries (the MCP limit). */
        private const val MAX_COMPLETIONS = 100

        /**
         * Server-defined JSON-RPC code for a read the host's confirmer declined; outside
         * `-32768..-32000`, which JSON-RPC and MCP reserve.
         */
        const val REQUEST_DECLINED = -31001

        /** Multi-page `resources/list` snapshots kept for follow-up pages. */
        private const val MAX_LIST_SNAPSHOTS = 16

        /** Items per `resources/list` page. */
        private const val PAGE_SIZE = 100

        /** Most resources one subscription may watch. */
        private const val MAX_SUBSCRIPTIONS = 100

        /** Most tool calls waiting for input at once, across clients. */
        private const val MAX_WAITING_CALLS = 64

        /** Most tool calls one client may have waiting for input, so it can't use up the rest. */
        private const val MAX_WAITING_PER_CLIENT = 8

        /** How long clients may cache lists and `server/discover`; changes also reach listeners at once. */
        private const val LIST_TTL_MS = 60_000L

        /** The `inputRequests` key of an elicitation (a tool asks one question at a time). */
        private const val INPUT_KEY = "elicitation"

        /**
         * Converts a [JsonElement] into the plain Kotlin type tool `execute()` implementations
         * actually check for (`as? Number`, `as? Boolean`, `as? List<*>`, `as? Map<*, *>`, `toString()`).
         *
         * Every non-string JSON primitive — numbers, booleans — used to fall through to
         * [JsonPrimitive.content] regardless of type, which is *always* the raw string form (`"5"`,
         * `"true"`) even for a bare JSON number or boolean literal. Arrays and objects used to become
         * their `toString()` JSON text. The net effect: any tool parameter that wasn't already a JSON
         * string silently became a `String` here, so `params["x"] as? Number`/`as? Boolean`/`as? List<*>`
         * in every tool's `execute()` always failed and fell back to that parameter's default — meaning
         * non-string arguments sent over the HTTP transport were never honored.
         */
        private fun JsonElement.toNativeValue(): Any? = when (this) {
            is JsonNull -> null
            is JsonPrimitive -> when {
                this.isString -> this.content
                this.content == "true" -> true
                this.content == "false" -> false
                else -> this.content.toLongOrNull() ?: this.content.toDoubleOrNull() ?: this.content
            }
            is JsonArray -> this.map { it.toNativeValue() }
            is JsonObject -> this.entries.associate { (k, v) -> k to v.toNativeValue() }
        }
    }
}
