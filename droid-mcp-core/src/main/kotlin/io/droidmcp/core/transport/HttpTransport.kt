package io.droidmcp.core.transport

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import io.droidmcp.core.AuditSink
import io.droidmcp.core.BrowserPairing
import io.droidmcp.core.ClientToolPolicy
import io.droidmcp.core.DROID_MCP_VERSION
import io.droidmcp.core.FileDownload
import io.droidmcp.core.FileUpload
import io.droidmcp.core.PromptRegistry
import io.droidmcp.core.ResourceRegistry
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.TransferLink
import io.droidmcp.core.UploadTarget
import io.droidmcp.core.protocol.McpEnvelope
import io.droidmcp.core.protocol.McpOutbound
import io.droidmcp.core.protocol.McpProtocolImpl
import io.droidmcp.core.protocol.ToolSchemas
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Ktor/Netty MCP server for desktop clients, speaking the Streamable HTTP transport of MCP
 * 2026-07-28. Exposes the JSON-RPC surface at `POST /mcp` (plus a `/health` probe),
 * enforces bearer auth via a [TokenStore] when [requireAuth] is set, optionally terminates TLS,
 * and advertises itself over mDNS (`_mcp._tcp`). Prefer building one through
 * [DroidMcp.Builder.enableHttpServer][io.droidmcp.core.DroidMcp.Builder.enableHttpServer]
 * rather than directly.
 *
 * Request hardening, applied before any tool runs:
 * - an `Origin` header outside [allowedOrigins] is rejected with 403 (DNS-rebinding / drive-by
 *   browser protection — native MCP clients send no `Origin`);
 * - `POST` bodies must be `application/json` (415 otherwise) and at most [MAX_BODY_BYTES] (413);
 * - every request must carry `MCP-Protocol-Version` and `Mcp-Method` headers, plus `Mcp-Name` for
 *   `tools/call`, `prompts/get` and `resources/read`, matching its body, and the `_meta` envelope
 *   (400 with `-32020`, `-32022` for an unsupported version, or `-32602`), unless it comes from an
 *   older client (below);
 * - `GET` and `DELETE` get 405: there are no sessions and no standalone server stream.
 *
 * A `tools/call` that reports progress answers with an SSE stream (when the client accepts
 * `text/event-stream`); a tool that asks the user something answers `input_required` and resumes
 * on the client's retry (see [McpProtocolImpl]). Every other reply is plain JSON.
 * `subscriptions/listen` opens an SSE stream that carries the
 * `notifications/{tools,resources,prompts}/list_changed` the client asked for whenever
 * [registry], [resources] or [prompts] change, `notifications/resources/updated` for the URIs it
 * named ([ResourceRegistry.notifyUpdated]), plus a keep-alive comment every [KEEPALIVE_MS] ms.
 * Revoking or replacing a client's token ends its subscriptions.
 *
 * `GET` and `PUT /files/{id}` move the files tools offered with
 * [offerTransfer][io.droidmcp.core.offerTransfer], behind the same address, origin and token checks:
 * an id works only with the token of the client it was made for ([TransferLinks]).
 *
 * `GET /`, `POST /pair` and `POST /pair/answer` are the only routes without a token. They exist
 * only while the user has a [BrowserPairing] window open, and never over HTTPS.
 *
 * **Older clients** ([McpProtocolImpl.LEGACY_PROTOCOL_VERSIONS]) open with `initialize` and send
 * neither the envelope nor the `Mcp-*` headers. They are served on the same endpoint, behind the
 * same auth, origin, approval and per-client checks, without a session id: tools, resources, prompts
 * and completions work; elicitation, subscriptions and change notifications don't. A request with an
 * `Mcp-Method` or `Mcp-Name` header is never taken for an older client's, so those headers always
 * match what runs.
 *
 * @param registry Tools to serve.
 * @param port Plaintext port; overridden by [TlsConfig.httpsPort] when [tls] is set.
 * @param bearerToken Fixed primary token (at least [MIN_TOKEN_LENGTH] characters); a random one is
 *   generated when null and [requireAuth] is true.
 * @throws IllegalArgumentException if [bearerToken] is shorter than [MIN_TOKEN_LENGTH].
 * @param requireAuth Require a `Bearer` token on every request. When false the server is open.
 * @param readOnly Serve only read-only tools.
 * @param context Android context for mDNS registration; mDNS is skipped when null.
 * @param serverVersion Version reported in the mDNS TXT record.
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

    /** Set before [start]; see [io.droidmcp.core.DroidMcp.Builder.pairInBrowser]. */
    internal var browserPairing: BrowserPairing? = null

    @Volatile private var server: EmbeddedServer<*, *>? = null
    /** False once [stop] has run, until the next [start]; a subscription opened then is ended at once. */
    @Volatile private var accepting = true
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

    /** One open `subscriptions/listen` stream. */
    private class Listener(
        val clientLabel: String,
        val subscriptionId: JsonElement,
        val filter: McpProtocolImpl.SubscriptionFilter,
        val channel: Channel<String>,
    )

    /**
     * How many times each client's token was revoked or replaced. A request remembers the value
     * at authentication; if it changes before the request parks a question or opens a
     * subscription, that token is dead and the request doesn't get to.
     */
    private val generations = ConcurrentHashMap<String, Long>()

    private fun generationOf(label: String): Long = generations[label] ?: 0L

    /** Addresses for the files tools offered; see [io.droidmcp.core.offerTransfer]. */
    private val transferLinks = TransferLinks()

    private val runningTransfers = AtomicInteger()

    /** Files being sent or received right now. */
    val activeTransfers: Int get() = runningTransfers.get()

    /** An upload that sends nothing for this long is given up: a computer that just vanished never closes it. */
    internal var uploadStallMs = STALL_SECONDS * 1_000L

    /** Open subscriptions, oldest first. Guarded by itself. */
    private val listeners = LinkedHashSet<Listener>()

    private fun listenerSnapshot(): List<Listener> = synchronized(listeners) { listeners.toList() }

    // Prompts and resource providers are visible only while their required tools are, so a tool
    // change can change those lists too.
    private val toolsChanged = {
        notifyListChanged(McpProtocolImpl.ListKind.TOOLS)
        if (resources.providers().isNotEmpty()) notifyListChanged(McpProtocolImpl.ListKind.RESOURCES)
        if (prompts.listPrompts().isNotEmpty()) notifyListChanged(McpProtocolImpl.ListKind.PROMPTS)
    }
    private val resourcesChanged = { notifyListChanged(McpProtocolImpl.ListKind.RESOURCES) }
    private val promptsChanged = { notifyListChanged(McpProtocolImpl.ListKind.PROMPTS) }

    /** Sent only to subscriptions that asked for the URI and whose client can still read it. */
    private val resourceUpdated: (String) -> Unit = { uri ->
        listenerSnapshot().forEach { l ->
            if (uri in l.filter.resourceUris && protocol.canRead(l.clientLabel, uri)) {
                l.channel.trySend(protocol.resourceUpdatedNotification(uri, l.subscriptionId))
            }
        }
    }

    init {
        // For the transport's lifetime; with no open subscription a change is simply not sent.
        registry.addChangeListener(toolsChanged)
        resources.addChangeListener(resourcesChanged)
        resources.addUpdateListener(resourceUpdated)
        prompts.addChangeListener(promptsChanged)
    }

    /**
     * Start the embedded server and register mDNS. No-op if already running; rethrows bind
     * failures. Synchronized with [stop] so concurrent start/stop can't orphan a bound server.
     */
    @Synchronized
    fun start() {
        if (server != null) return
        accepting = true
        val tlsConfig = tls
        server = embeddedServer(
            factory = Netty,
            configure = {
                // HTTP/1.1 only. With HTTP/2 on, Netty negotiates ALPN over HTTPS and drops clients
                // that offer none (Node's https module, openssl s_client) right after the handshake.
                enableHttp2 = false
                // Ktor's 10 s would end a long download at the first Wi-Fi hiccup.
                responseWriteTimeoutSeconds = STALL_SECONDS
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

    /** Tell every subscription that asked for [kind] changes. Never blocks: a full stream drops its oldest message. */
    private fun notifyListChanged(kind: McpProtocolImpl.ListKind) {
        listenerSnapshot().forEach { l ->
            val wanted = when (kind) {
                McpProtocolImpl.ListKind.TOOLS -> l.filter.toolsListChanged
                McpProtocolImpl.ListKind.RESOURCES -> l.filter.resourcesListChanged
                McpProtocolImpl.ListKind.PROMPTS -> l.filter.promptsListChanged
            }
            if (wanted) l.channel.trySend(protocol.listChangedNotification(kind, l.subscriptionId))
        }
    }

    /**
     * Close [listener]'s stream the way the spec asks of a server: a final response to its
     * `subscriptions/listen` request, then the end of the stream.
     */
    private fun endListener(listener: Listener) {
        synchronized(listeners) { listeners.remove(listener) }
        listener.channel.trySend(protocol.subscriptionEnded(listener.subscriptionId))
        listener.channel.close()
    }

    /** Close the subscriptions of every client [matching] (e.g. one whose token was revoked). */
    private fun endListeners(matching: (String) -> Boolean) {
        listenerSnapshot().filter { matching(it.clientLabel) }.forEach(::endListener)
    }

    /** Installs the `/mcp` and `/health` routes; `internal` so tests can mount it in `testApplication`. */
    internal fun Application.installMcpModule() {
        install(ContentNegotiation) { json() }
        // A client that hangs up cancels its call, so a tool (or an approval) nobody waits for stops.
        // A call parked on a question isn't affected: its request was answered.
        install(HttpRequestLifecycle) { cancelCallOnClose = true }
        routing {
            route("/mcp") {
                post {
                    if (!checkOrigin(call)) return@post
                    val clientLabel = authenticate(call) ?: return@post
                    // The body comes later; a revoke or token replacement meanwhile must still count.
                    val generation = generationOf(clientLabel)
                    val clientStillValid = { generationOf(clientLabel) == generation }

                    if (call.request.contentType().withoutParameters() != ContentType.Application.Json) {
                        call.respond(HttpStatusCode.UnsupportedMediaType, """{"error":"Content-Type must be application/json"}""")
                        return@post
                    }
                    val body = readBoundedBody(call) ?: return@post

                    // Parsed once here (the checks below need the body) and handed to the protocol.
                    val parsed = runCatching { Json.parseToJsonElement(body) }.getOrNull()
                    if (parsed == null) {
                        respondJson(call, protocol.handleMessage(body, clientLabel, outbound = null), HttpStatusCode.BadRequest) // -32700
                        return@post
                    }
                    val request = parsed as? JsonObject
                    val method = (request?.get("method") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    val legacy = request != null && method != null && isLegacy(call, request, method)
                    // Requests must agree with their headers; an older client sends none, and
                    // notifications carry no rules.
                    if (request != null && method != null && !legacy && request["id"] != null) {
                        checkRequest(call, request, method)?.let { rejection ->
                            respondJson(call, rejection, HttpStatusCode.BadRequest)
                            return@post
                        }
                    }
                    if (request != null && !legacy && method == "subscriptions/listen" && request["id"] != null) {
                        listen(call, request, clientLabel, clientStillValid)
                        return@post
                    }

                    val canStream = method == "tools/call" && acceptsEventStream(call)
                    val baseUrl = baseUrl(call)
                    respondToMessage(call, canStream, request?.get("id"), legacy) { outbound ->
                        protocol.handleParsed(parsed, clientLabel, outbound, clientStillValid, legacy) { toolName, transfer ->
                            val link = transferLinks.create(clientLabel, toolName, transfer, clientStillValid)
                            TransferLink("$baseUrl/files/${link.id}", TransferLinks.TTL_MS / 1000)
                        }
                    }
                }

                // 2026-07-28 has no server stream and no sessions to end: subscriptions/listen replaces
                // both. Older clients take 405 to mean the server offers neither.
                get {
                    if (!checkOrigin(call)) return@get
                    respondMethodNotAllowed(call)
                }
                delete {
                    if (!checkOrigin(call)) return@delete
                    respondMethodNotAllowed(call)
                }
            }

            route("/files/{id}") {
                get {
                    val link = transferLink(call) ?: return@get
                    val download = link.transfer as? FileDownload
                    if (download == null) respondMethodNotAllowed(call, "PUT") else sendFile(call, link, download)
                }
                put {
                    val link = transferLink(call) ?: return@put
                    val upload = link.transfer as? FileUpload
                    if (upload == null) respondMethodNotAllowed(call, "GET") else receiveFile(call, link, upload)
                }
            }

            get("/") {
                if (!checkAddress(call)) return@get
                val text = openPairing()?.pageText()
                if (text == null) {
                    call.respond(HttpStatusCode.NotFound)
                    return@get
                }
                val nonce = TokenStore.generateToken()
                pairingHeaders(call)
                call.response.header("Content-Security-Policy", PairingPage.contentSecurityPolicy(nonce))
                call.respondText(PairingPage.html(text, nonce), ContentType.Text.Html.withCharset(Charsets.UTF_8))
            }
            post("/pair") {
                val (pairing, host) = pairingRequest(call) ?: return@post
                val asked = pairing.ask(call.request.local.remoteAddress, host.substringBeforePort(), host.port())
                if (asked == null) {
                    call.respond(HttpStatusCode.NotFound)
                    return@post
                }
                respondPairing(call, buildJsonObject {
                    put("ticket", asked.first)
                    put("code", asked.second)
                })
            }
            post("/pair/answer") {
                val (pairing, _) = pairingRequest(call) ?: return@post
                when (val answer = pairing.answer(call.request.header(TICKET_HEADER))) {
                    BrowserPairing.Answer.No -> call.respond(HttpStatusCode.NotFound)
                    BrowserPairing.Answer.Wait -> respondPairing(call, JsonObject(emptyMap()))
                    is BrowserPairing.Answer.Yes -> respondPairing(call, buildJsonObject {
                        putJsonArray("snippets") {
                            answer.snippets.forEach { s -> addJsonObject { put("label", s.label); put("text", s.text) } }
                        }
                    })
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

    /** Not over HTTPS: see [BrowserPairing]. */
    private fun openPairing(): BrowserPairing? = browserPairing?.takeIf { !isTlsEnabled }

    private fun pairingHeaders(call: ApplicationCall) {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.response.header("X-Content-Type-Options", "nosniff")
        call.response.header("Referrer-Policy", "no-referrer")
    }

    private suspend fun respondPairing(call: ApplicationCall, body: JsonObject) {
        pairingHeaders(call)
        call.respondText(body.toString(), ContentType.Application.Json)
    }

    /**
     * The pairing and the `Host` of a request that comes from our own page, or null once it was
     * refused. The `Origin`, which browsers always send with a POST, must be this very address, and
     * the address one that can only mean the phone: a website's name pointed at it (DNS rebinding)
     * isn't.
     */
    private suspend fun pairingRequest(call: ApplicationCall): Pair<BrowserPairing, String>? {
        if (!checkAddress(call)) return null
        val pairing = openPairing()
        if (pairing?.pageOpen() != true) {
            call.respond(HttpStatusCode.NotFound)
            return null
        }
        val host = call.request.header(HttpHeaders.Host)?.trim().orEmpty()
        if (!OWN_HOST.matches(host) || !call.request.header(HttpHeaders.Origin).equals("http://$host", ignoreCase = true)) {
            call.respond(HttpStatusCode.Forbidden, """{"error":"Origin not allowed"}""")
            return null
        }
        return pairing to host
    }

    private suspend fun respondMethodNotAllowed(call: ApplicationCall, allowed: String = "POST") {
        call.response.header(HttpHeaders.Allow, allowed)
        call.respond(HttpStatusCode.MethodNotAllowed, """{"error":"Use $allowed"}""")
    }

    /**
     * Where the client reaches this server: the `Host` it used, which over `adb forward` or a VPN
     * isn't an address the phone knows itself by. Anything that isn't a plain host falls back to the
     * address the request arrived on.
     */
    private fun baseUrl(call: ApplicationCall): String {
        val host = call.request.header(HttpHeaders.Host)?.trim()?.takeIf(PLAIN_HOST::matches)
            ?: call.request.local.localAddress.let { if (':' in it) "[${it.substringBefore('%')}]:$activePort" else "$it:$activePort" }
        return "${if (isTlsEnabled) "https" else "http"}://$host"
    }

    /** The link this request names, after the same checks as `/mcp`; null once an error was answered. */
    private suspend fun transferLink(call: ApplicationCall): TransferLinks.Link? {
        if (!checkOrigin(call)) return null
        val clientLabel = authenticate(call) ?: return null
        val link = call.parameters["id"]?.let { transferLinks.find(it, clientLabel) }
        if (link == null) {
            respondError(call, HttpStatusCode.NotFound, "This link doesn't exist, has expired or belongs to another client")
            return null
        }
        if (!mayUse(link)) {
            respondError(call, HttpStatusCode.Forbidden, "This client may no longer use ${link.toolName}")
            return null
        }
        return link
    }

    /** The token still works and the tool that made [link], and those it stands on, are still open to its client. */
    private fun mayUse(link: TransferLinks.Link): Boolean =
        accepting && link.clientStillValid() && protocol.canUse(link.clientLabel, link.transfer.requiredTools + link.toolName)

    private suspend fun respondError(call: ApplicationCall, status: HttpStatusCode, message: String) =
        call.respondText(buildJsonObject { put("error", message) }.toString(), ContentType.Application.Json, status)

    /** Runs one transfer: counted in [activeTransfers] and audited, whether [block] returns an error, throws or is cancelled. */
    private suspend fun transfer(link: TransferLinks.Link, name: String, block: suspend () -> String?) {
        val startedAt = System.nanoTime()
        var error: String? = "cancelled: the connection was closed"
        runningTransfers.incrementAndGet()
        try {
            error = block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = e.message ?: e::class.java.simpleName
            throw e
        } finally {
            runningTransfers.decrementAndGet()
            protocol.auditTransfer(name, link.clientLabel, link.transfer.auditArguments, error, (System.nanoTime() - startedAt) / 1_000_000)
        }
    }

    private suspend fun sendFile(call: ApplicationCall, link: TransferLinks.Link, download: FileDownload) =
        transfer(link, "files/download") {
            // One range is enough to resume a broken download. If-Range has nothing to compare with here.
            val asked = call.request.header(HttpHeaders.Range)?.takeIf { call.request.header(HttpHeaders.IfRange) == null }
                ?.let(::parseRangesSpecifier)?.takeIf { it.unit == RangeUnits.Bytes.unitToken && it.ranges.size == 1 }
            val range = asked?.mergeToSingle(download.size)
            if (asked != null && range == null) {
                call.response.header(HttpHeaders.ContentRange, "bytes */${download.size}")
                val message = "The file has only ${download.size} bytes"
                respondError(call, HttpStatusCode.RequestedRangeNotSatisfiable, message)
                return@transfer message
            }
            val input = try {
                openOrClose(download.open) { it.close() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = e.message ?: "The file can't be read any more"
                respondError(call, HttpStatusCode.Gone, message)
                return@transfer message
            }
            input.use {
                call.response.header(
                    HttpHeaders.ContentDisposition,
                    ContentDisposition.Attachment.withParameter(ContentDisposition.Parameters.FileNameAsterisk, download.fileName).toString(),
                )
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header(HttpHeaders.AcceptRanges, RangeUnits.Bytes.unitToken)
                if (range != null) call.response.header(HttpHeaders.ContentRange, "bytes ${range.first}-${range.last}/${download.size}")
                val length = if (range == null) download.size else range.last - range.first + 1
                val status = if (range == null) HttpStatusCode.OK else HttpStatusCode.PartialContent
                val type = runCatching { ContentType.parse(download.mimeType) }.getOrDefault(ContentType.Application.OctetStream)
                call.respondBytesWriter(type, status, length) {
                    if (range != null) withContext(Dispatchers.IO) { input.skipFully(range.first) }
                    val buffer = ByteArray(TRANSFER_BUFFER)
                    var left = length
                    while (left > 0) {
                        if (!mayUse(link)) error("access was withdrawn")
                        val read = withContext(Dispatchers.IO) { input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()) }
                        // Shorter than announced: breaking off tells the client the file is incomplete.
                        if (read < 0) error("the file got shorter while it was being sent")
                        writeFully(buffer, 0, read)
                        left -= read
                    }
                }
            }
            null
        }

    private suspend fun receiveFile(call: ApplicationCall, link: TransferLinks.Link, upload: FileUpload) {
        // The announced size is what shows a cut-off upload for what it is.
        val size = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()?.takeIf { it >= 0 }
        if (size == null) {
            respondError(call, HttpStatusCode.LengthRequired, "Send the file with a Content-Length")
            return
        }
        if (size > upload.maxBytes) {
            respondError(call, HttpStatusCode.PayloadTooLarge, "At most ${upload.maxBytes} bytes fit")
            return
        }
        if (!link.busy.compareAndSet(false, true)) {
            respondError(call, HttpStatusCode.Conflict, "An upload to this link is already running")
            return
        }
        try {
            transfer(link, "files/upload") {
                val target = try {
                    openOrClose({ upload.open(size) }) { it.abort() }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = e.message ?: "The file can't be written"
                    respondError(call, HttpStatusCode.Conflict, message)
                    return@transfer message
                }
                val saved = try {
                    saveBody(call, link, target, size)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val message = e.message ?: "The file can't be written"
                    respondError(call, HttpStatusCode.Conflict, message)
                    return@transfer message
                }
                transferLinks.remove(link)
                call.respondText(ToolSchemas.toJsonElement(saved).toString(), ContentType.Application.Json, HttpStatusCode.Created)
                null
            }
        } finally {
            link.busy.set(false)
        }
    }

    /** Writes exactly [size] bytes of the request to [target] and commits it, or aborts it and throws. */
    private suspend fun saveBody(call: ApplicationCall, link: TransferLinks.Link, target: UploadTarget, size: Long): Map<String, Any?> {
        var committed = false
        try {
            val body = call.receiveChannel()
            val buffer = ByteArray(TRANSFER_BUFFER)
            var received = 0L
            while (true) {
                val read = withTimeoutOrNull(uploadStallMs) { body.readAvailable(buffer) }
                    ?: error("nothing arrived for ${uploadStallMs / 1_000} s, after $received of $size bytes")
                if (read < 0) break
                received += read
                if (received > size) error("more data arrived than announced")
                if (!mayUse(link)) error("access was withdrawn")
                withContext(Dispatchers.IO) { target.write(buffer, read) }
            }
            if (received != size) error("the upload broke off after $received of $size bytes")
            if (!mayUse(link)) error("access was withdrawn")
            // Not cancellable: once the file is in place it must not be aborted as well.
            return withContext(NonCancellable + Dispatchers.IO) { target.commit().also { committed = true } }
        } finally {
            if (!committed) withContext(NonCancellable + Dispatchers.IO) { runCatching { target.abort() } }
        }
    }

    /** 403 unless the request arrived on an address [acceptLocalAddress] accepts. */
    private suspend fun checkAddress(call: ApplicationCall): Boolean {
        val accepts = acceptLocalAddress ?: return true
        if (runCatching { accepts(call.request.local.localAddress) }.getOrDefault(false)) return true
        call.respond(HttpStatusCode.Forbidden, """{"error":"Not served on this network"}""")
        return false
    }

    /** 403 unless [checkAddress] passes and the request has no `Origin` or one listed in [allowedOrigins]. */
    private suspend fun checkOrigin(call: ApplicationCall): Boolean {
        if (!checkAddress(call)) return false
        val origin = call.request.header(HttpHeaders.Origin) ?: return true
        if (origin in allowedOrigins) return true
        call.respond(HttpStatusCode.Forbidden, """{"error":"Origin not allowed"}""")
        return false
    }

    /**
     * Whether [request] comes from a client older than 2026-07-28: its `_meta` names no protocol
     * version, and it is either `initialize` or has no `Mcp-Method` or `Mcp-Name` header and, in
     * `MCP-Protocol-Version`, nothing (before 2025-06-18) or an older version. Anything else is held
     * to the 2026-07-28 rules.
     */
    private fun isLegacy(call: ApplicationCall, request: JsonObject, method: String): Boolean {
        if (McpEnvelope.isPresent(request["params"] as? JsonObject)) return false
        if (method == "initialize") return true
        if (call.request.header(METHOD_HEADER) != null || call.request.header(NAME_HEADER) != null) return false
        val version = call.request.header(PROTOCOL_VERSION_HEADER) ?: return true
        return version.trim() in McpProtocolImpl.LEGACY_PROTOCOL_VERSIONS
    }

    /**
     * The JSON-RPC error for a request whose headers break the 2026-07-28 rules, or null when it
     * is fine: `MCP-Protocol-Version` and `Mcp-Method` are required and must match the body
     * (`-32020`, or `-32022` for a version we don't speak), and so must `Mcp-Name` for
     * `tools/call`, `prompts/get` (the name) and `resources/read` (the URI). The `_meta` envelope
     * is checked here too, so a request without it gets 400 like the header errors.
     */
    private fun checkRequest(call: ApplicationCall, request: JsonObject, method: String): String? {
        val id = request["id"]
        fun mismatch(message: String) = errorResponse(id, McpEnvelope.HEADER_MISMATCH, message)

        val version = call.request.header(PROTOCOL_VERSION_HEADER) ?: return mismatch("Missing $PROTOCOL_VERSION_HEADER header")
        val versionValue = decodeHeader(version) ?: return mismatch("Invalid $PROTOCOL_VERSION_HEADER header")
        if (versionValue !in McpProtocolImpl.SUPPORTED_PROTOCOL_VERSIONS) {
            val rejection = McpEnvelope.unsupportedVersion(versionValue, McpProtocolImpl.LEGACY_PROTOCOL_VERSIONS)
            return errorResponse(id, rejection.code, rejection.message, rejection.data)
        }
        val methodHeader = call.request.header(METHOD_HEADER) ?: return mismatch("Missing $METHOD_HEADER header")
        if (decodeHeader(methodHeader) != method) return mismatch("Header mismatch: $METHOD_HEADER does not match the body's method")

        val params = request["params"] as? JsonObject ?: JsonObject(emptyMap())
        val metaVersion = ((params["_meta"] as? JsonObject)?.get(McpEnvelope.PROTOCOL_VERSION) as? JsonPrimitive)?.contentOrNull
        if (metaVersion != null && metaVersion != versionValue) {
            return mismatch("Header mismatch: $PROTOCOL_VERSION_HEADER does not match the body's protocol version")
        }
        val nameField = when (method) {
            "tools/call", "prompts/get" -> "name"
            "resources/read" -> "uri"
            else -> null
        }
        if (nameField != null) {
            val nameHeader = call.request.header(NAME_HEADER) ?: return mismatch("Missing $NAME_HEADER header")
            val bodyName = (params[nameField] as? JsonPrimitive)?.contentOrNull
            // A body without the field is the protocol's -32602.
            if (bodyName != null && decodeHeader(nameHeader) != bodyName) {
                return mismatch("Header mismatch: $NAME_HEADER does not match the body's $nameField")
            }
        }
        return when (val check = McpEnvelope.read(params, McpProtocolImpl.LEGACY_PROTOCOL_VERSIONS)) {
            is McpEnvelope.Rejection -> errorResponse(id, check.code, check.message, check.data)
            is McpEnvelope.Request -> null
        }
    }

    /** A header value, decoding the spec's `=?base64?…?=` form; null when that form is malformed. */
    private fun decodeHeader(value: String): String? {
        val trimmed = value.trim()
        if (!trimmed.startsWith(BASE64_PREFIX) || !trimmed.endsWith(BASE64_SUFFIX) ||
            trimmed.length < BASE64_PREFIX.length + BASE64_SUFFIX.length
        ) return trimmed
        val encoded = trimmed.substring(BASE64_PREFIX.length, trimmed.length - BASE64_SUFFIX.length)
        return runCatching { Base64.getDecoder().decode(encoded).toString(Charsets.UTF_8) }.getOrNull()
    }

    private fun errorResponse(id: JsonElement?, code: Int, message: String, data: JsonElement? = null): String =
        Json.encodeToString(JsonObject.serializer(), buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id ?: JsonNull)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
                data?.let { put("data", it) }
            }
        })

    /**
     * Serves a `subscriptions/listen`: an SSE stream that opens with the acknowledgement, then
     * carries the notifications the subscription asked for, plus a keep-alive comment every
     * [KEEPALIVE_MS] ms, until the client closes it or the server ends it. A client keeps at most
     * [MAX_LISTENERS_PER_CLIENT] open; a new one beyond that ends its oldest.
     */
    private suspend fun listen(call: ApplicationCall, request: JsonObject, clientLabel: String, clientStillValid: () -> Boolean) {
        if (!acceptsEventStream(call)) {
            call.respond(HttpStatusCode.NotAcceptable, """{"error":"Accept must include text/event-stream"}""")
            return
        }
        val open = when (val outcome = protocol.openSubscription(request, clientLabel)) {
            is McpProtocolImpl.Listen.Refused -> {
                respondJson(call, outcome.response, requestId = request["id"])
                return
            }
            is McpProtocolImpl.Listen.Open -> outcome
        }
        val channel = Channel<String>(STREAM_BUFFER, BufferOverflow.DROP_OLDEST)
        val listener = Listener(clientLabel, open.subscriptionId, open.filter, channel)
        val evicted = synchronized(listeners) {
            listeners += listener
            listeners.filter { it.clientLabel == clientLabel }.dropLast(MAX_LISTENERS_PER_CLIENT)
        }
        evicted.forEach(::endListener)
        // The server may have stopped, or the token been revoked, since this request began; their
        // sweeps ran before the add (checked after it, so one of the two always catches it).
        if (!accepting || !clientStillValid()) endListener(listener)
        try {
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            call.response.header(ACCEL_BUFFERING_HEADER, "no")
            call.respondBytesWriter(ContentType.Text.EventStream) {
                writeSseEvent(open.acknowledgement)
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
            synchronized(listeners) { listeners.remove(listener) }
            channel.close()
        }
    }

    /**
     * Runs [handle] and answers [call]. When [canStream], messages the protocol sends while the
     * call runs (progress) switch the reply to an SSE stream that carries them followed by the
     * final response; a call that sends nothing still gets plain JSON, so clients that never ask
     * for progress see no difference.
     */
    private suspend fun respondToMessage(
        call: ApplicationCall,
        canStream: Boolean,
        requestId: JsonElement?,
        legacy: Boolean,
        handle: suspend (McpOutbound?) -> String,
    ) = coroutineScope {
        if (!canStream) {
            respondJson(call, handle(null), requestId = requestId, legacy = legacy)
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
            respondJson(call, result.await(), requestId = requestId, legacy = legacy)
            return@coroutineScope
        }
        call.response.header(HttpHeaders.CacheControl, "no-cache")
        call.response.header(ACCEL_BUFFERING_HEADER, "no")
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

    /**
     * Writes a JSON-RPC reply, with the status the spec pairs with its error: 404 for an unknown
     * method, 400 for malformed requests and version errors ([checkRequest] answers the header and
     * envelope ones before the protocol sees them, with [status] 400). An empty reply
     * (a notification, a cancelled request) is 202. For a [legacy] client an unknown method stays 200:
     * to it, 404 means its session ended.
     */
    private suspend fun respondJson(
        call: ApplicationCall,
        response: String,
        status: HttpStatusCode? = null,
        requestId: JsonElement? = null,
        legacy: Boolean = false,
    ) {
        if (response.isEmpty()) {
            call.respond(HttpStatusCode.Accepted)
            return
        }
        val chosen = status ?: when (errorCode(response, requestId)) {
            null -> HttpStatusCode.OK
            -32601 -> if (legacy) HttpStatusCode.OK else HttpStatusCode.NotFound
            -32700, -32600, McpEnvelope.HEADER_MISMATCH, McpEnvelope.UNSUPPORTED_PROTOCOL_VERSION -> HttpStatusCode.BadRequest
            else -> HttpStatusCode.OK
        }
        call.respondText(response, ContentType.Application.Json, chosen)
    }

    /**
     * The JSON-RPC error code of [response], read from its fixed prefix rather than by parsing a
     * reply that may carry megabytes of image data. The protocol writes `jsonrpc`, `id`, then
     * `error` or `result`; the id is the request's, or null when it couldn't be read.
     */
    private fun errorCode(response: String, requestId: JsonElement?): Int? {
        for (id in listOfNotNull(requestId, JsonNull).distinct()) {
            val prefix = """{"jsonrpc":"2.0","id":$id,"error":{"code":"""
            if (response.startsWith(prefix)) {
                return response.substring(prefix.length, minOf(response.length, prefix.length + 12))
                    .takeWhile { it == '-' || it.isDigit() }
                    .toIntOrNull()
            }
        }
        return null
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

    /** Stop the server and unregister mDNS. No-op if not running. */
    @Synchronized
    fun stop() {
        unregisterNsd()
        val running = server
        server = null
        accepting = false
        // End open subscriptions first so their responses finish instead of holding the
        // engine's grace period open.
        endListeners { true }
        transferLinks.removeIf { true }
        running?.stop(1000, 2000)
        // Tools waiting on a client's answer won't get one from this server any more.
        protocol.abandonWaitingCalls()
    }

    /** Whether the embedded server is currently running. */
    fun isRunning(): Boolean = server != null

    /**
     * Rotate the primary bearer token, invalidating the old one. Paired-client
     * tokens are unaffected. Returns the new token, or `null` on an open server.
     * Surface the new value in a fresh pairing QR.
     */
    fun rotateToken(): String? = tokenStore?.rotatePrimary()?.also { dropClient(TokenStore.PRIMARY_LABEL) }

    /**
     * Mint a revocable token for a named client. Re-pairing an existing label
     * replaces its token. Returns the new token, or `null` on an open server.
     * @throws IllegalArgumentException if [label] is blank or [TokenStore.PRIMARY_LABEL].
     */
    fun pairClient(label: String): String? = tokenStore?.pair(label)?.also {
        // The old token stops working, so do its subscriptions and questions.
        dropClient(label)
    }

    /**
     * Re-register a persisted paired client with its existing token. No-op on an open server.
     * Restoring a known label with a different token replaces its token: the old token's
     * subscriptions and the calls waiting for its answers end.
     * @throws IllegalArgumentException if the token is shorter than [MIN_TOKEN_LENGTH].
     */
    fun restoreClient(client: TokenStore.PairedClient) {
        val store = tokenStore ?: return
        require(client.token.length >= MIN_TOKEN_LENGTH) { "token must be at least $MIN_TOKEN_LENGTH characters" }
        val previous = store.pairedClients().firstOrNull { it.label == client.label }
        store.restore(client)
        // Restoring a label with a new token replaces the old one (the app's "Replace token").
        if (previous != null && previous.token != client.token) dropClient(client.label)
    }

    /** Revoke a paired client's token. @return true if a client with that label existed. */
    fun revokeClient(label: String): Boolean = (tokenStore?.revoke(label) ?: false).also { revoked ->
        if (revoked) dropClient(label)
    }

    /**
     * [label]'s token was revoked or replaced: end its subscriptions and the tool calls waiting
     * for its answer, so the old token's connections and a new holder of the label get neither.
     */
    private fun dropClient(label: String) {
        // First, so a request authenticated before this point fails its later check.
        generations.merge(label, 1L, Long::plus)
        endListeners { it == label }
        transferLinks.removeIf { it == label }
        protocol.abandonWaitingCalls { it == label }
    }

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
        private const val MAX_NSD_NAME_LENGTH = 63
        private const val BEARER_PREFIX = "Bearer "
        private const val PROTOCOL_VERSION_HEADER = "MCP-Protocol-Version"
        private const val METHOD_HEADER = "Mcp-Method"
        private const val NAME_HEADER = "Mcp-Name"
        private const val ACCEL_BUFFERING_HEADER = "X-Accel-Buffering"
        private const val BASE64_PREFIX = "=?base64?"
        private const val BASE64_SUFFIX = "?="
        private const val TRANSFER_BUFFER = 64 * 1024
        private const val STALL_SECONDS = 60
        /** A host name or address with an optional port, as `Host` carries it. */
        private val PLAIN_HOST = Regex("(?:[A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+])(?::\\d{1,5})?")
        private const val TICKET_HEADER = "Pairing-Ticket"
        /** An IP address, `localhost` or a `.local` name, with an optional port: never a name from public DNS. */
        private val OWN_HOST = Regex("(?:\\d{1,3}(?:\\.\\d{1,3}){3}|\\[[0-9A-Fa-f:.]+]|localhost|[A-Za-z0-9-]+\\.local)(?::\\d{1,5})?", RegexOption.IGNORE_CASE)

        private fun String.substringBeforePort(): String = replace(Regex(":\\d+$"), "")

        /** Browsers leave the port out when it's HTTP's own. */
        private fun String.port(): Int = Regex(":(\\d+)$").find(this)?.groupValues?.get(1)?.toInt() ?: 80

        /** Messages a slow subscription reader can fall behind by before the oldest are dropped. */
        private const val STREAM_BUFFER = 64
        /** Open `subscriptions/listen` streams one client may keep. */
        private const val MAX_LISTENERS_PER_CLIENT = 8
        /** Interval between keep-alive comments on an idle `subscriptions/listen` stream. */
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
