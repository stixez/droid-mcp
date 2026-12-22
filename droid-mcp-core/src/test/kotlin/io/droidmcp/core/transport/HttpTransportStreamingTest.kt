package io.droidmcp.core.transport

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.ElicitationResult
import io.droidmcp.core.McpTool
import io.droidmcp.core.ResourceContents
import io.droidmcp.core.ResourceProvider
import io.droidmcp.core.ResourceRegistry
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.elicit
import io.droidmcp.core.protocol.TEST_PROTOCOL_VERSION
import io.droidmcp.core.protocol.withEnvelope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.TimeUnit

/**
 * `subscriptions/listen` over a real Netty server. Ktor's test engine buffers a streamed body
 * until it completes, so a stream that stays open can't be tested there.
 */
class HttpTransportStreamingTest {

    private val token = "test-token-0123456789"
    private val port = ServerSocket(0).use { it.localPort }

    private val askTool = object : McpTool {
        override val name = "ask"
        override val description = "a tool the inbox depends on"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>) = ToolResult.success(emptyMap())
    }

    /** Asks the user something and reports what it got back. */
    private val answered = CompletableDeferred<ElicitationResult?>()
    private val questionTool = object : McpTool {
        override val name = "question"
        override val description = "asks the user"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            answered.complete(elicit("Sure?", mapOf("type" to "object", "properties" to emptyMap<String, Any>())))
            return ToolResult.success(emptyMap())
        }
    }

    /** Runs until cancelled. */
    private val started = CompletableDeferred<Unit>()
    private val stopped = CompletableDeferred<Unit>()
    private val endlessTool = object : McpTool {
        override val name = "endless"
        override val description = "never finishes"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult = try {
            started.complete(Unit)
            awaitCancellation()
        } finally {
            stopped.complete(Unit)
        }
    }

    private val registry = ToolRegistry().apply {
        register(endlessTool)
        register(askTool)
        register(questionTool)
    }
    private val resources = ResourceRegistry()

    private val transport = HttpTransport(
        registry = registry,
        port = port,
        bearerToken = token,
        resources = resources,
    ).also { it.start() }

    private val http = HttpClient.newHttpClient()

    @AfterEach
    fun tearDown() = transport.stop()

    /** A `subscriptions/listen` request with the headers and envelope a 2026-07-28 client sends. */
    private fun listenRequest(id: Int, notifications: String, auth: String = token, sse: Boolean = true): HttpRequest =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
            .header("Authorization", "Bearer $auth")
            .header("Content-Type", "application/json")
            .apply { if (sse) header("Accept", "application/json, text/event-stream") }
            .header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            .header("Mcp-Method", "subscriptions/listen")
            .POST(HttpRequest.BodyPublishers.ofString(
                withEnvelope("""{"jsonrpc":"2.0","id":$id,"method":"subscriptions/listen","params":{"notifications":$notifications}}""")
            ))
            .build()

    /** Opens a subscription; the first message (the acknowledgement) is already checked and taken. */
    private fun listen(id: Int, notifications: String, auth: String = token): Pair<JsonObject, Iterator<String>> {
        val response = http.send(listenRequest(id, notifications, auth), HttpResponse.BodyHandlers.ofLines())
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.headers().firstValue("Content-Type").get()).startsWith("text/event-stream")
        val events = response.body().iterator().asSequence().filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }.iterator()
        val ack = Json.parseToJsonElement(events.next()).jsonObject
        assertThat(ack["method"]!!.jsonPrimitive.content).isEqualTo("notifications/subscriptions/acknowledged")
        assertThat(ack.subscriptionId()).isEqualTo(id.toString())
        return ack to events
    }

    private fun JsonObject.subscriptionId(): String =
        this["params"]!!.jsonObject["_meta"]!!.jsonObject["io.modelcontextprotocol/subscriptionId"]!!.jsonPrimitive.content

    private fun Iterator<String>.nextMessage(): JsonObject = Json.parseToJsonElement(next()).jsonObject

    private fun registerLateTool(name: String) = registry.register(object : McpTool {
        override val name = name
        override val description = "registered after start"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>) = ToolResult.success(emptyMap())
    })

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `closing the connection stops the call`() = runBlocking {
        val body = withEnvelope("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"endless"}}""")
        Socket("127.0.0.1", port).use { socket ->
            socket.getOutputStream().write(
                ("POST /mcp HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nAuthorization: Bearer $token\r\n" +
                    "Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n" +
                    "MCP-Protocol-Version: $TEST_PROTOCOL_VERSION\r\nMcp-Method: tools/call\r\nMcp-Name: endless\r\n" +
                    "Content-Length: ${body.toByteArray().size}\r\n\r\n$body").toByteArray(),
            )
            started.await()
            assertThat(stopped.isCompleted).isFalse()
        }
        withTimeout(5_000) { stopped.await() }
    }

    /** A provider for `phone://inbox`, readable while the `ask` tool is visible. */
    private val inbox = object : ResourceProvider {
        override val requiredTools = setOf("ask")
        override fun handles(uri: String) = uri == "phone://inbox"
        override suspend fun read(uri: String): List<ResourceContents> = listOf(ResourceContents.Text(uri, "hi"))
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a subscription hears the list changes it asked for, tagged with its id`() {
        val (ack, events) = listen(5, """{"toolsListChanged":true,"resourcesListChanged":true}""")
        val agreed = ack["params"]!!.jsonObject["notifications"]!!.jsonObject
        assertThat(agreed.keys).containsExactly("toolsListChanged", "resourcesListChanged")

        registerLateTool("late")
        val toolsChanged = events.nextMessage()
        assertThat(toolsChanged["method"]!!.jsonPrimitive.content).isEqualTo("notifications/tools/list_changed")
        assertThat(toolsChanged.subscriptionId()).isEqualTo("5")

        resources.register(object : ResourceProvider {
            override fun handles(uri: String) = false
            override suspend fun read(uri: String): List<ResourceContents>? = null
        })
        assertThat(events.nextMessage()["method"]!!.jsonPrimitive.content).isEqualTo("notifications/resources/list_changed")

        // Provider visibility follows tool visibility, so a tool change now refreshes resources too.
        registry.setToolEnabled("ask", false)
        assertThat(events.next()).contains("notifications/tools/list_changed")
        assertThat(events.next()).contains("notifications/resources/list_changed")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a subscription gets nothing it didn't ask for`() {
        resources.register(inbox)
        val (_, resourcesOnly) = listen(1, """{"resourcesListChanged":true}""")
        registerLateTool("late")
        // The tool change also changes the resource list (providers follow tools); only that arrives.
        assertThat(resourcesOnly.next()).contains("notifications/resources/list_changed")
        registerLateTool("later")
        assertThat(resourcesOnly.next()).contains("notifications/resources/list_changed")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a subscriber hears updates to its URIs, others and other URIs don't`() {
        resources.register(inbox)
        val (ack, events) = listen(1, """{"toolsListChanged":true,"resourceSubscriptions":["phone://inbox","phone://nothing"]}""")
        // A URI nobody serves is left out of what the server agreed to.
        val agreed = ack["params"]!!.jsonObject["notifications"]!!.jsonObject["resourceSubscriptions"]!!.jsonArray
        assertThat(agreed.map { it.jsonPrimitive.content }).containsExactly("phone://inbox")
        val (_, bystander) = listen(2, """{"toolsListChanged":true}""")

        resources.notifyUpdated("phone://elsewhere")
        resources.notifyUpdated("phone://inbox")
        val update = events.nextMessage()
        assertThat(update["method"]!!.jsonPrimitive.content).isEqualTo("notifications/resources/updated")
        assertThat(update["params"]!!.jsonObject["uri"]!!.jsonPrimitive.content).isEqualTo("phone://inbox")
        assertThat(update.subscriptionId()).isEqualTo("1")

        // The bystander's next event is the tool change: no update reached it.
        registerLateTool("late")
        assertThat(bystander.next()).contains("notifications/tools/list_changed")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `gating the tool off stops the updates`() {
        resources.register(inbox)
        val (_, events) = listen(1, """{"toolsListChanged":true,"resourceSubscriptions":["phone://inbox"]}""")
        registry.setToolEnabled("ask", false)
        assertThat(events.next()).contains("notifications/tools/list_changed")
        resources.notifyUpdated("phone://inbox")
        registerLateTool("later")
        assertThat(events.next()).contains("notifications/tools/list_changed")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `stopping the server ends the subscription with a final response`() {
        val (_, events) = listen(9, """{"toolsListChanged":true}""")
        transport.stop()
        val last = events.nextMessage()
        assertThat(last["id"]!!.jsonPrimitive.content).isEqualTo("9")
        val result = last["result"]!!.jsonObject
        assertThat(result["resultType"]!!.jsonPrimitive.content).isEqualTo("complete")
        assertThat(result["_meta"]!!.jsonObject["io.modelcontextprotocol/subscriptionId"]!!.jsonPrimitive.content).isEqualTo("9")
        assertThat(events.hasNext()).isFalse()
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `stopping the server cancels a question waiting for its answer`() {
        val call = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/mcp"))
            .header("Authorization", "Bearer $token")
            .header("Content-Type", "application/json")
            .header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", "question")
            .POST(HttpRequest.BodyPublishers.ofString(
                withEnvelope("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"question"}}""", """{"elicitation":{}}""")
            ))
            .build()
        val reply = http.send(call, HttpResponse.BodyHandlers.ofString()).body()
        assertThat(reply).contains("input_required")
        transport.stop()
        assertThat(runBlocking { withTimeout(5_000) { answered.await() } }!!.action).isEqualTo(ElicitationResult.Action.CANCEL)
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `revoking a client's token ends its subscriptions only`() {
        val laptopToken = transport.pairClient("laptop")!!
        val (_, laptop) = listen(1, """{"toolsListChanged":true}""", auth = laptopToken)
        val (_, primary) = listen(2, """{"toolsListChanged":true}""")
        transport.revokeClient("laptop")
        assertThat(laptop.nextMessage()).containsKey("result")
        assertThat(laptop.hasNext()).isFalse()
        registerLateTool("late")
        assertThat(primary.next()).contains("notifications/tools/list_changed")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `restoring a client with a new token ends the old token's subscriptions`() {
        val oldToken = "laptop-token-0123456789"
        transport.restoreClient(TokenStore.PairedClient("laptop", oldToken, createdAt = 0L))
        val (_, laptop) = listen(1, """{"toolsListChanged":true}""", auth = oldToken)
        // Restoring the same token (a server rebuild) changes nothing.
        transport.restoreClient(TokenStore.PairedClient("laptop", oldToken, createdAt = 0L))
        registerLateTool("late")
        assertThat(laptop.next()).contains("notifications/tools/list_changed")
        // A new token for the label (the app's "Replace token") ends it.
        transport.restoreClient(TokenStore.PairedClient("laptop", "laptop-token-new-0123456789", createdAt = 0L))
        assertThat(laptop.nextMessage()).containsKey("result")
        assertThat(laptop.hasNext()).isFalse()
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a client opening too many subscriptions loses its oldest`() {
        val (_, oldest) = listen(1, """{"toolsListChanged":true}""")
        val newer = (2..9).map { listen(it, """{"toolsListChanged":true}""").second }
        assertThat(oldest.nextMessage()["id"]!!.jsonPrimitive.content).isEqualTo("1")
        assertThat(oldest.hasNext()).isFalse()
        registerLateTool("late")
        newer.forEach { assertThat(it.next()).contains("notifications/tools/list_changed") }
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `listen needs an event-stream Accept and a well-formed filter`() {
        val noSse = http.send(listenRequest(1, "{}", sse = false), HttpResponse.BodyHandlers.ofString())
        assertThat(noSse.statusCode()).isEqualTo(406)
        val badFilter = http.send(listenRequest(2, """{"toolsListChanged":"yes"}"""), HttpResponse.BodyHandlers.ofString())
        assertThat(badFilter.body()).contains("-32602")
    }
}
