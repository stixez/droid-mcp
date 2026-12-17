package io.droidmcp.core.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.droidmcp.core.AuditSink
import io.droidmcp.core.ClientToolPolicy
import io.droidmcp.core.DROID_MCP_VERSION
import io.droidmcp.core.PromptRegistry
import io.droidmcp.core.ResourceRegistry
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.protocol.McpOutbound
import io.droidmcp.core.protocol.McpProtocolImpl
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Ktor/Netty MCP server for desktop clients, speaking the Streamable HTTP transport. Exposes the
 * JSON-RPC surface at `POST /mcp` (plus `GET /mcp` for the server stream, `DELETE /mcp` to end a
 * session, and a `/health` probe),
 * enforces bearer auth via a [TokenStore] when [requireAuth] is set, optionally terminates TLS,
 * and advertises itself over mDNS (`_mcp._tcp`). Prefer building one through
 * [DroidMcp.Builder.enableHttpServer][io.droidmcp.core.DroidMcp.Builder.enableHttpServer]
 * rather than directly.
 *
 * Request hardening, applied before any tool runs:
 * - an `Origin` header outside [allowedOrigins] is rejected with 403 (DNS-rebinding / drive-by
 *   browser protection — native MCP clients send no `Origin`);
 * - `POST` bodies must be `application/json` (415 otherwise) and at most [MAX_BODY_BYTES] (413);
 * - an `MCP-Protocol-Version` header outside
 *   [McpProtocolImpl.SUPPORTED_PROTOCOL_VERSIONS] is rejected with 400;
 * - every request after `initialize` must carry the `Mcp-Session-Id` issued to the same client
 *   (400 when missing, 404 when unknown or owned by another client).
 *
 * A `tools/call` that reports progress or asks for elicitation answers with an SSE stream (when the
 * client accepts `text/event-stream`); every other reply is plain JSON. `GET /mcp` opens the
 * session's standalone SSE stream (one per session; a new one replaces the old), which carries
 * `notifications/{tools,resources,prompts}/list_changed` whenever [registry], [resources] or
 * [prompts] change, `notifications/resources/updated` for resources the session subscribed to
 * ([ResourceRegistry.notifyUpdated]), plus a keep-alive comment every [KEEPALIVE_MS] ms.
 *
 * @param registry Tools to serve.
 * @param port Plaintext port; overridden by [TlsConfig.httpsPort] when [tls] is set.
 * @param bearerToken Fixed primary token (at least [MIN_TOKEN_LENGTH] characters); a random one is
 *   generated when null and [requireAuth] is true.
 * @throws IllegalArgumentException if [bearerToken] is shorter than [MIN_TOKEN_LENGTH].
 * @param requireAuth Require a `Bearer` token on every request. When false the server is open.
 * @param readOnly Serve only read-only tools.
 * @param context Android context for mDNS registration; mDNS is skipped when null.
 * @param serverVersion Version reported in `initialize` and the mDNS TXT record.
 * @param auditSink Optional per-call audit hook.
 * @param tls TLS material; when set the server binds HTTPS and exposes [tlsFingerprint].
 * @param allowedOrigins Exact `Origin` values (scheme://host[:port]) permitted to call the server.
 * @param resources Resource providers served by the `resources/...` methods.
 * @param prompts Prompts served by the `prompts/...` methods.
 * @param host Interface to listen on. The default, `0.0.0.0`, is every interface; `127.0.0.1`
 *   accepts only connections from the phone itself, such as `adb forward` over USB, and skips mDNS.
 * @param clientPolicy Which tools each client (by its token's label) may see and call; null
 *   allows every client every tool.
 * @param acceptLocalAddress Which of the phone's own addresses may take requests, checked on every
 *   request with the address it arrived on (e.g. `"100.101.102.103"`). Others get 403. Use it to
 *   serve a VPN such as Tailscale only when the user wants that. Null accepts every address.
 */
class HttpTransport(
    private val registry: ToolRegistry,
    private val port: Int = 8080,
    bearerToken: String? = null,
    private val requireAuth: Boolean = true,
    private val readOnly: Boolean = false,
    private val context: Context? = null,
    private val serverVersion: String = DROID_MCP_VERSION,
    auditSink: AuditSink? = null,
    private val tls: TlsConfig? = null,
    private val allowedOrigins: Set<String> = emptySet(),
    private val resources: ResourceRegistry = ResourceRegistry(),
    private val prompts: PromptRegistry = PromptRegistry(),
    private val host: String = ALL_INTERFACES,
    clientPolicy: ClientToolPolicy? = null,
    private val acceptLocalAddress: ((String) -> Boolean)? = null,
) {
    init {
        require(bearerToken == null || bearerToken.length >= MIN_TOKEN_LENGTH) {
            "bearerToken must be at least $MIN_TOKEN_LENGTH characters"
        }
    }

    /** The constructor before [acceptLocalAddress] was added, kept for binary compatibility. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        registry: ToolRegistry,
        port: Int = 8080,
        bearerToken: String? = null,
        requireAuth: Boolean = true,
        readOnly: Boolean = false,
        context: Context? = null,
        serverVersion: String = DROID_MCP_VERSION,
        auditSink: AuditSink? = null,
        tls: TlsConfig? = null,
        allowedOrigins: Set<String> = emptySet(),
        resources: ResourceRegistry = ResourceRegistry(),
        prompts: PromptRegistry = PromptRegistry(),
        host: String = ALL_INTERFACES,
        clientPolicy: ClientToolPolicy? = null,
    ) : this(
        registry, port, bearerToken, requireAuth, readOnly, context, serverVersion, auditSink, tls,
        allowedOrigins, resources, prompts, host, clientPolicy, null,
    )

    /** The constructor before `clientPolicy` was added, kept for binary compatibility. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        registry: ToolRegistry,
        port: Int = 8080,
        bearerToken: String? = null,
        requireAuth: Boolean = true,
        readOnly: Boolean = false,
        context: Context? = null,
        serverVersion: String = DROID_MCP_VERSION,
        auditSink: AuditSink? = null,
        tls: TlsConfig? = null,
        allowedOrigins: Set<String> = emptySet(),
        resources: ResourceRegistry = ResourceRegistry(),
        prompts: PromptRegistry = PromptRegistry(),
        host: String = ALL_INTERFACES,
    ) : this(
        registry, port, bearerToken, requireAuth, readOnly, context, serverVersion, auditSink, tls,
        allowedOrigins, resources, prompts, host, null, null,
    )

    /** The constructor before [host] was added, kept for binary compatibility. */
    @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        registry: ToolRegistry,
        port: Int = 8080,
        bearerToken: String? = null,
        requireAuth: Boolean = true,
        readOnly: Boolean = false,
        context: Context? = null,
        serverVersion: String = DROID_MCP_VERSION,
        auditSink: AuditSink? = null,
        tls: TlsConfig? = null,
        allowedOrigins: Set<String> = emptySet(),
        resources: ResourceRegistry = ResourceRegistry(),
        prompts: PromptRegistry = PromptRegistry(),
    ) : this(
        registry, port, bearerToken, requireAuth, readOnly, context, serverVersion, auditSink, tls,
        allowedOrigins, resources, prompts, ALL_INTERFACES, null, null,
    )

    /**
     * Bearer-token authority. `null` when [requireAuth] is false (open server).
     * Seeded with the caller-supplied token if any, otherwise a random primary.
     */
    private val tokenStore: TokenStore? = if (requireAuth) TokenStore(bearerToken) else null

    /** Current primary token, or `null` on an open server. Tracks [rotateToken]. */
    val effectiveToken: String? get() = tokenStore?.primaryToken

    /** Whether the server terminates TLS. */
    val isTlsEnabled: Boolean get() = tls != null

    /**
     * SHA-256 fingerprint of the server certificate to pin in the pairing QR,
     * or `null` when TLS is disabled. See [TlsConfig.certFingerprintSha256].
     */
    val tlsFingerprint: String? get() = tls?.certFingerprintSha256

    /** Port the server actually binds — the HTTPS port when TLS is on. */
    private val activePort: Int get() = tls?.httpsPort ?: port

    /** mDNS service name advertised on the network, derived from the device model (sanitised, ≤63 chars). */
    val mdnsServiceName: String = run {
        // Build.MODEL is null in JVM unit tests (android.jar stubs) and theoretically on odd ROMs.
        val sanitized = (Build.MODEL ?: "device").replace(Regex("[^A-Za-z0-9-]"), "-")
        "droid-mcp-$sanitized".take(MAX_NSD_NAME_LENGTH)
    }

    @Volatile private var server: EmbeddedServer<*, *>? = null
    @Volatile private var nsdRegistration: NsdManager.RegistrationListener? = null
    private val protocol = McpProtocolImpl(
        registry,
        readOnly = readOnly,
        auditSink = auditSink,
        resources = resources,
        prompts = prompts,
        notifiesListChanged = true,
        clientPolicy = clientPolicy,
    )

    /** Open `GET /mcp` streams, by session id. */
    private val streams = ConcurrentHashMap<String, Channel<String>>()

    // Prompts and resource providers are visible only while their required tools are, so a tool
    // change can change those lists too.
    private val toolsChanged = {
        broadcast(protocol.listChangedNotification(McpProtocolImpl.ListKind.TOOLS))
        if (resources.providers().isNotEmpty()) broadcast(protocol.listChangedNotification(McpProtocolImpl.ListKind.RESOURCES))
        if (prompts.listPrompts().isNotEmpty()) broadcast(protocol.listChangedNotification(McpProtocolImpl.ListKind.PROMPTS))
    }
    private val resourcesChanged = { broadcast(protocol.listChangedNotification(McpProtocolImpl.ListKind.RESOURCES)) }
    private val promptsChanged = { broadcast(protocol.listChangedNotification(McpProtocolImpl.ListKind.PROMPTS)) }

    /** Sent only to sessions that subscribed to the URI and can still read it. */
    private val resourceUpdated: (String) -> Unit = { uri ->
        streams.forEach { (sessionId, stream) ->
            val label = sessions[sessionId] ?: return@forEach
            protocol.resourceUpdatedNotification(sessionId, label, uri)?.let { stream.trySend(it) }
        }
    }

    init {
        // For the transport's lifetime; with no open stream a change is simply not sent.
        registry.addChangeListener(toolsChanged)
        resources.addChangeListener(resourcesChanged)
        resources.addUpdateListener(resourceUpdated)
        prompts.addChangeListener(promptsChanged)
    }

    /**
     * Session id -> label of the client that created it (LRU-bounded). An evicted session is
     * also ended in the protocol, so per-session state there can't outlive it.
     */
    private val sessions: MutableMap<String, String> = Collections.synchronizedMap(
        object : LinkedHashMap<String, String>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: Map.Entry<String, String>?): Boolean {
                val evict = size > MAX_SESSIONS
                if (evict && eldest != null) endSession(eldest.key)
                return evict
            }
        }
    )

    /**
     * Start the embedded server and register mDNS. No-op if already running; rethrows bind
     * failures. Synchronized with [stop] so concurrent start/stop can't orphan a bound server.
     */
    @Synchronized
    fun start() {
        if (server != null) return
        val tlsConfig = tls
        server = embeddedServer(
            factory = Netty,
            configure = {
                // HTTP/1.1 only. With HTTP/2 on, Netty negotiates ALPN over HTTPS and drops clients
                // that offer none (Node's https module, openssl s_client) right after the handshake.
                enableHttp2 = false
                if (tlsConfig == null) {
                    connector {
                        host = this@HttpTransport.host
                        port = this@HttpTransport.port
                    }
                } else {
                    sslConnector(
                        keyStore = tlsConfig.keyStore,
                        keyAlias = tlsConfig.keyAlias,
                        keyStorePassword = { tlsConfig.keyStorePassword },
                        privateKeyPassword = { tlsConfig.privateKeyPassword },
                    ) {
                        host = this@HttpTransport.host
                        port = tlsConfig.httpsPort
                    }
                }
            },
            module = { installMcpModule() },
        ).start(wait = false)
        registerNsd()
    }

    /** Push [message] to every open session stream. Never blocks: a full stream drops its oldest message. */
    private fun broadcast(message: String) {
        streams.values.forEach { it.trySend(message) }
    }

    /** End [sessionId] in the protocol and close its server stream, if open. */
    private fun endSession(sessionId: String) {
        protocol.endSession(sessionId)
        streams.remove(sessionId)?.close()
    }

    /** Installs the `/mcp` and `/health` routes; `internal` so tests can mount it in `testApplication`. */
    internal fun Application.installMcpModule() {
        install(ContentNegotiation) { json() }
        routing {
            route("/mcp") {
                post {
                    if (!checkOrigin(call) || !checkProtocolVersion(call)) return@post
                    val clientLabel = authenticate(call) ?: return@post

                    if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
                        call.respond(HttpStatusCode.UnsupportedMediaType, """{"error":"Content-Type must be application/json"}""")
                        return@post
                    }
                    val body = readBoundedBody(call) ?: return@post

                    // Parsed once here (the routing below needs `method`) and handed to the protocol.
                    val parsed = runCatching { Json.parseToJsonElement(body) }.getOrNull()
                    val method = ((parsed as? JsonObject)?.get("method") as? JsonPrimitive)?.contentOrNull
                    val isInitialize = method == "initialize"
                    val sessionId = call.request.header(SESSION_HEADER)

                    if (!isInitialize) {
                        if (sessionId == null) {
                            call.respond(HttpStatusCode.BadRequest, """{"error":"Missing Mcp-Session-Id header"}""")
                            return@post
                        }
                        if (sessions[sessionId] != clientLabel) {
                            call.respond(HttpStatusCode.NotFound, """{"error":"Unknown session"}""")
                            return@post
                        }
                    }

                    // Minted up front so capabilities declared at initialize attach to it; only
                    // registered (and returned) if initialize succeeds.
                    val effectiveSession = if (isInitialize) UUID.randomUUID().toString() else sessionId
                    val canStream = method == "tools/call" && acceptsEventStream(call)

                    respondToMessage(call, canStream, afterResult = { response ->
                        if (isInitialize && effectiveSession != null && response.isNotEmpty() && isSuccessResponse(response)) {
                            sessions[effectiveSession] = clientLabel
                            call.response.header(SESSION_HEADER, effectiveSession)
                        }
                    }) { outbound ->
                        if (parsed != null) {
                            protocol.handleParsed(parsed, clientLabel, effectiveSession, outbound)
                        } else {
                            protocol.handleMessage(body, clientLabel, effectiveSession, outbound) // -32700
                        }
                    }
                }

                // The session's standalone server stream: list_changed notifications and keep-alives.
                get {
                    if (!checkOrigin(call) || !checkProtocolVersion(call)) return@get
                    val clientLabel = authenticate(call) ?: return@get
                    if (!acceptsEventStream(call)) {
                        call.respond(HttpStatusCode.NotAcceptable, """{"error":"Accept must include text/event-stream"}""")
                        return@get
                    }
                    val sessionId = call.request.header(SESSION_HEADER)
                    if (sessionId == null) {
                        call.respond(HttpStatusCode.BadRequest, """{"error":"Missing Mcp-Session-Id header"}""")
                        return@get
                    }
                    if (sessions[sessionId] != clientLabel) {
                        call.respond(HttpStatusCode.NotFound, """{"error":"Unknown session"}""")
                        return@get
                    }
                    val channel = Channel<String>(STREAM_BUFFER, BufferOverflow.DROP_OLDEST)
                    streams.put(sessionId, channel)?.close()
                    // A DELETE or eviction may have ended the session between the check above and
                    // the put; its streams.remove ran before ours existed, so close it here.
                    if (sessions[sessionId] != clientLabel) {
                        streams.remove(sessionId, channel)
                        channel.close()
                        call.respond(HttpStatusCode.NotFound, """{"error":"Unknown session"}""")
                        return@get
                    }
                    try {
                        call.response.header(HttpHeaders.CacheControl, "no-cache")
                        call.respondBytesWriter(ContentType.Text.EventStream) {
                            // A comment first, so the client sees the stream open straight away.
                            writeStringUtf8(": connected\n\n")
                            flush()
                            while (true) {
                                // select, not withTimeoutOrNull around a receive: cancelling a
                                // receive that already took an element would drop that message.
                                @OptIn(ExperimentalCoroutinesApi::class)
                                val next = select {
                                    channel.onReceiveCatching { it }
                                    onTimeout(KEEPALIVE_MS) { null }
                                }
                                if (next == null) {
                                    writeStringUtf8(": keepalive\n\n")
                                    flush()
                                    continue
                                }
                                writeSseEvent(next.getOrNull() ?: break)
                            }
                        }
                    } finally {
                        streams.remove(sessionId, channel)
                    }
                }

                delete {
                    if (!checkOrigin(call) || !checkProtocolVersion(call)) return@delete
                    val clientLabel = authenticate(call) ?: return@delete

                    val sessionId = call.request.header(SESSION_HEADER)
                    val removed = sessionId != null && synchronized(sessions) {
                        if (sessions[sessionId] == clientLabel) sessions.remove(sessionId) != null else false
                    }
                    if (removed) endSession(sessionId)
                    call.respond(if (removed) HttpStatusCode.OK else HttpStatusCode.NotFound)
                }
            }

            get("/health") {
                if (!checkOrigin(call)) return@get
                if (authenticate(call) == null) return@get

                call.respondText(
                    """{"status":"ok","tools":${registry.listEnabledTools().size},"readonly":$readOnly}""",
                    ContentType.Application.Json
                )
            }
        }
    }

    /**
     * 403 unless the request arrived on an address [acceptLocalAddress] accepts and has no `Origin`
     * or one listed in [allowedOrigins].
     */
    private suspend fun checkOrigin(call: ApplicationCall): Boolean {
        val accepts = acceptLocalAddress
        if (accepts != null && !runCatching { accepts(call.request.local.localAddress) }.getOrDefault(false)) {
            call.respond(HttpStatusCode.Forbidden, """{"error":"Not served on this network"}""")
            return false
        }
        val origin = call.request.header(HttpHeaders.Origin) ?: return true
        if (origin in allowedOrigins) return true
        call.respond(HttpStatusCode.Forbidden, """{"error":"Origin not allowed"}""")
        return false
    }

    /**
     * Runs [handle] and answers [call]. When [canStream], messages the protocol sends while the
     * call runs (progress, elicitation requests) switch the reply to an SSE stream that carries
     * them followed by the final response; a call that sends nothing still gets plain JSON, so
     * clients that never ask for progress see no difference. [afterResult] runs before any
     * header is written (JSON path only).
     */
    private suspend fun respondToMessage(
        call: ApplicationCall,
        canStream: Boolean,
        afterResult: (String) -> Unit,
        handle: suspend (McpOutbound?) -> String,
    ) = coroutineScope {
        if (!canStream) {
            val response = handle(null)
            afterResult(response)
            respondJson(call, response)
            return@coroutineScope
        }
        val events = Channel<String>(Channel.UNLIMITED)
        val result = async { handle(McpOutbound { events.send(it) }) }
        // select is biased to its first clause, and a fast tool can queue events *and* finish
        // before we look — so prefer events, and re-check the queue before settling on JSON.
        val firstEvent = select {
            events.onReceive { it }
            result.onAwait { null }
        } ?: events.tryReceive().getOrNull()
        if (firstEvent == null) {
            val response = result.await()
            afterResult(response)
            respondJson(call, response)
            return@coroutineScope
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.respondBytesWriter(ContentType.Text.EventStream) {
            writeSseEvent(firstEvent)
            while (true) {
                val next = select {
                    events.onReceive { it }
                    result.onAwait { null }
                }
                if (next != null) {
                    writeSseEvent(next)
                    continue
                }
                // Drain anything sent just before the result, then close with the response.
                while (true) writeSseEvent(events.tryReceive().getOrNull() ?: break)
                val response = result.await()
                if (response.isNotEmpty()) writeSseEvent(response)
                break
            }
        }
    }

    private suspend fun respondJson(call: ApplicationCall, response: String) {
        if (response.isNotEmpty()) {
            call.respondText(response, ContentType.Application.Json)
        } else {
            call.respond(HttpStatusCode.Accepted)
        }
    }

    private suspend fun ByteWriteChannel.writeSseEvent(json: String) {
        writeStringUtf8("event: message\ndata: $json\n\n")
        flush()
    }

    /** Streamable HTTP clients list both types in `Accept`; stream only when they allow SSE. */
    private fun acceptsEventStream(call: ApplicationCall): Boolean =
        call.request.header(HttpHeaders.Accept)
            ?.split(',')
            ?.any { it.substringBefore(';').trim().equals("text/event-stream", ignoreCase = true) }
            ?: false

    /** 400 when an `MCP-Protocol-Version` header names a revision this server doesn't speak. */
    private suspend fun checkProtocolVersion(call: ApplicationCall): Boolean {
        val version = call.request.header(PROTOCOL_VERSION_HEADER) ?: return true
        if (version in McpProtocolImpl.SUPPORTED_PROTOCOL_VERSIONS) return true
        call.respond(HttpStatusCode.BadRequest, """{"error":"Unsupported MCP-Protocol-Version"}""")
        return false
    }

    /** Reads the body up to [MAX_BODY_BYTES]; responds 413 and returns null when it is larger. */
    private suspend fun readBoundedBody(call: ApplicationCall): String? {
        val declared = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (declared != null && declared > MAX_BODY_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return null
        }
        val bytes = call.receiveChannel().readBuffer(MAX_BODY_BYTES + 1L).readByteArray()
        if (bytes.size > MAX_BODY_BYTES) {
            call.respond(HttpStatusCode.PayloadTooLarge)
            return null
        }
        return bytes.toString(Charsets.UTF_8)
    }

    private fun isSuccessResponse(response: String): Boolean = runCatching {
        (Json.parseToJsonElement(response) as? JsonObject)?.containsKey("result") == true
    }.getOrDefault(false)

    /** Stop the server and unregister mDNS. No-op if not running. */
    @Synchronized
    fun stop() {
        unregisterNsd()
        // Close open server streams first so their responses finish instead of holding the
        // engine's grace period open.
        streams.values.forEach { it.close() }
        server?.stop(1000, 2000)
        server = null
        // Only now, with no request left in flight, so an initialize served during the grace
        // period can't register a session that outlives stop().
        synchronized(sessions) {
            sessions.keys.forEach(::endSession)
            sessions.clear()
        }
    }

    /** Whether the embedded server is currently running. */
    fun isRunning(): Boolean = server != null

    /**
     * Rotate the primary bearer token, invalidating the old one. Paired-client
     * tokens are unaffected. Returns the new token, or `null` on an open server.
     * Surface the new value in a fresh pairing QR.
     */
    fun rotateToken(): String? = tokenStore?.rotatePrimary()

    /**
     * Mint a revocable token for a named client. Re-pairing an existing label
     * replaces its token. Returns the new token, or `null` on an open server.
     */
    fun pairClient(label: String): String? = tokenStore?.pair(label)

    /**
     * Re-register a persisted paired client with its existing token. No-op on an open server.
     * @throws IllegalArgumentException if the token is shorter than [MIN_TOKEN_LENGTH].
     */
    fun restoreClient(client: TokenStore.PairedClient) {
        val store = tokenStore ?: return
        require(client.token.length >= MIN_TOKEN_LENGTH) { "token must be at least $MIN_TOKEN_LENGTH characters" }
        store.restore(client)
    }

    /** Revoke a paired client's token. @return true if a client with that label existed. */
    fun revokeClient(label: String): Boolean = tokenStore?.revoke(label) ?: false

    /** Snapshot of paired clients (excludes the primary). Empty on an open server. */
    fun pairedClients(): List<TokenStore.PairedClient> = tokenStore?.pairedClients() ?: emptyList()

    /**
     * Authenticate a request against the token store.
     * @return the owning client label ([TokenStore.PRIMARY_LABEL] for the primary
     *   token, [ANONYMOUS_LABEL] on an open server), or `null` if the request was
     *   rejected — in which case a 401 has already been written.
     */
    private suspend fun authenticate(call: ApplicationCall): String? {
        val store = tokenStore ?: return ANONYMOUS_LABEL
        // RFC 7235: the auth scheme is case-insensitive, but it must be present.
        val token = call.request.header(HttpHeaders.Authorization)
            ?.takeIf { it.length > BEARER_PREFIX.length && it.startsWith(BEARER_PREFIX, ignoreCase = true) }
            ?.substring(BEARER_PREFIX.length)
            ?.trim()
        val label = store.verify(token)
        if (label == null) {
            call.response.header("WWW-Authenticate", "Bearer realm=\"droid-mcp\"")
            call.respond(HttpStatusCode.Unauthorized, """{"error":"Invalid or missing token"}""")
        }
        return label
    }

    companion object {
        private const val MAX_SESSIONS = 1024
        private const val MAX_NSD_NAME_LENGTH = 63
        private const val BEARER_PREFIX = "Bearer "
        private const val SESSION_HEADER = "Mcp-Session-Id"
        private const val PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version"
        /** Messages a slow `GET /mcp` reader can fall behind by before the oldest are dropped. */
        private const val STREAM_BUFFER = 64
        /** Interval between keep-alive comments on an idle `GET /mcp` stream. */
        const val KEEPALIVE_MS: Long = 25_000
        /** Largest accepted `POST /mcp` body, in bytes. */
        const val MAX_BODY_BYTES: Int = 4 * 1024 * 1024
        /** Listen on every interface (the default `host`). */
        const val ALL_INTERFACES: String = "0.0.0.0"
        /** Listen only for connections from the phone itself, e.g. `adb forward`. */
        const val LOOPBACK: String = "127.0.0.1"
        /** Minimum length for a caller-supplied bearer token. */
        const val MIN_TOKEN_LENGTH: Int = 16
        /** Label attributed to requests on an open (no-auth) server. */
        const val ANONYMOUS_LABEL: String = "anonymous"
    }

    /** `localhost`, 127/8 and `::1`, from the text alone, so it never waits on DNS. */
    private fun isLoopback(host: String): Boolean {
        val h = host.trim().removeSurrounding("[", "]").lowercase()
        return h == "localhost" || h.startsWith("127.") || h == "::1" || h == "0:0:0:0:0:0:0:1"
    }

    private fun registerNsd() {
        // Nobody on the network can connect, so there's nothing to announce.
        if (isLoopback(host)) return
        val ctx = context ?: return
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        val info = NsdServiceInfo().apply {
            serviceName = mdnsServiceName
            serviceType = "_mcp._tcp."
            port = activePort
            setAttribute("version", serverVersion)
            setAttribute("auth", if (requireAuth) "bearer" else "none")
            setAttribute("readonly", readOnly.toString())
            setAttribute("tls", isTlsEnabled.toString())
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                nsdRegistration = null
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {
                nsdRegistration = null
            }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) {
                nsdRegistration = null
            }
        }
        nsdRegistration = listener
        try {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (_: Exception) {
            nsdRegistration = null
        }
    }

    private fun unregisterNsd() {
        val ctx = context ?: return
        val listener = nsdRegistration ?: return
        val nsd = ctx.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
        try {
            nsd.unregisterService(listener)
        } catch (_: Exception) {
        }
        nsdRegistration = null
    }
}
