package io.droidmcp.core.transport

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.McpTool
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.elicit
import io.droidmcp.core.protocol.McpProtocolImpl
import io.droidmcp.core.protocol.TEST_PROTOCOL_VERSION
import io.droidmcp.core.protocol.withEnvelope
import io.droidmcp.core.reportProgress
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Base64

/** Route-level behaviour of [HttpTransport]: auth, origin, the 2026-07-28 headers, limits. */
class HttpTransportTest {

    private val token = "test-token-0123456789"

    private val echoTool = object : McpTool {
        override val name = "echo"
        override val description = "Echoes input"
        override val parameters = listOf(ToolParameter("message", "m", ParameterType.STRING, required = true))
        override suspend fun execute(params: Map<String, Any>) = ToolResult.success(mapOf("echo" to params["message"]))
    }

    private val progressTool = object : McpTool {
        override val name = "slow"
        override val description = "reports progress"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            reportProgress(1.0, 2.0, "half")
            reportProgress(2.0, 2.0)
            return ToolResult.success(mapOf("done" to true))
        }
    }

    private val askTool = object : McpTool {
        override val name = "ask"
        override val description = "asks the user"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            val answer = elicit(
                "Pick a colour",
                mapOf("type" to "object", "properties" to mapOf("colour" to mapOf("type" to "string"))),
            ) ?: return ToolResult.success(mapOf("action" to "unsupported"))
            return ToolResult.success(mapOf("action" to answer.action.name, "colour" to answer.content["colour"]))
        }
    }

    private fun transport(allowedOrigins: Set<String> = emptySet()) = HttpTransport(
        registry = ToolRegistry().apply { register(echoTool); register(progressTool); register(askTool) },
        bearerToken = token,
        allowedOrigins = allowedOrigins,
    )

    private fun mcpTest(
        transport: HttpTransport = transport(),
        block: suspend ApplicationTestBuilder.() -> Unit,
    ) = testApplication {
        application { with(transport) { installMcpModule() } }
        block()
    }

    /**
     * POSTs [body] the way a 2026-07-28 client does: with the `_meta` envelope and the
     * `MCP-Protocol-Version`, `Mcp-Method` and `Mcp-Name` headers matching it, unless [raw].
     */
    private suspend fun HttpClient.rpc(
        body: String,
        auth: String? = "Bearer $token",
        raw: Boolean = false,
        capabilities: String = "{}",
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = post("/mcp") {
        auth?.let { header(HttpHeaders.Authorization, it) }
        contentType(ContentType.Application.Json)
        if (raw) {
            setBody(body)
        } else {
            val message = Json.parseToJsonElement(body).jsonObject
            val method = message["method"]!!.jsonPrimitive.content
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", method)
            val params = message["params"] as? JsonObject
            val name = when (method) {
                "tools/call", "prompts/get" -> params?.get("name")
                "resources/read" -> params?.get("uri")
                else -> null
            }
            name?.let { header("Mcp-Name", it.jsonPrimitive.content) }
            setBody(withEnvelope(body, capabilities))
        }
        configure()
    }

    private suspend fun HttpResponse.errorCode(): Int? =
        Json.parseToJsonElement(bodyAsText()).jsonObject["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int

    private val list = """{"jsonrpc":"2.0","id":1,"method":"tools/list"}"""

    @Test
    fun `missing token is 401 with WWW-Authenticate`() = mcpTest {
        val response = client.rpc(list, auth = null)
        assertThat(response.status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(response.headers[HttpHeaders.WWWAuthenticate]).contains("Bearer")
    }

    @Test
    fun `bearer scheme is case-insensitive but required`() = mcpTest {
        val lower = client.rpc(list, auth = "bearer $token")
        assertThat(lower.status).isEqualTo(HttpStatusCode.OK)
        val bare = client.rpc(list, auth = token)
        assertThat(bare.status).isEqualTo(HttpStatusCode.Unauthorized)
    }

    @Test
    fun `foreign origin is rejected before auth`() = mcpTest {
        val response = client.rpc(list) { header(HttpHeaders.Origin, "https://evil.example") }
        assertThat(response.status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `allowlisted origin is accepted`() = mcpTest(transport(setOf("http://localhost:6274"))) {
        val response = client.rpc(list) { header(HttpHeaders.Origin, "http://localhost:6274") }
        assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    }

    @Test
    fun `text-plain body is 415`() = mcpTest {
        val response = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Text.Plain)
            setBody(list)
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.UnsupportedMediaType)
    }

    @Test
    fun `oversized body is 413`() = mcpTest {
        val huge = "x".repeat(HttpTransport.MAX_BODY_BYTES + 10)
        val response = client.rpc(huge, raw = true)
        assertThat(response.status).isEqualTo(HttpStatusCode.PayloadTooLarge)
    }

    @Test
    fun `a round trip with the 2026-07-28 headers`() = mcpTest {
        val discovered = client.rpc("""{"jsonrpc":"2.0","id":1,"method":"server/discover"}""")
        assertThat(discovered.status).isEqualTo(HttpStatusCode.OK)
        assertThat(discovered.bodyAsText()).contains("\"supportedVersions\":[\"2026-07-28\"]")
        assertThat(discovered.headers["Mcp-Session-Id"]).isNull()

        val called = client.rpc("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hi"}}}""")
        assertThat(called.status).isEqualTo(HttpStatusCode.OK)
        assertThat(called.bodyAsText()).contains("hi")
    }

    @Test
    fun `a missing protocol version or method header is 400 with -32020`() = mcpTest {
        val noVersion = client.rpc(list, raw = true) {
            setBody(withEnvelope(list))
            header("Mcp-Method", "tools/list")
        }
        assertThat(noVersion.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(noVersion.errorCode()).isEqualTo(-32020)

        val noMethod = client.rpc(list, raw = true) {
            setBody(withEnvelope(list))
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
        }
        assertThat(noMethod.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(noMethod.errorCode()).isEqualTo(-32020)
    }

    @Test
    fun `headers that disagree with the body are 400 with -32020`() = mcpTest {
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"x"}}}"""
        val wrongMethod = client.rpc(list, raw = true) {
            setBody(withEnvelope(list))
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/call")
        }
        assertThat(wrongMethod.errorCode()).isEqualTo(-32020)

        val noName = client.rpc(call, raw = true) {
            setBody(withEnvelope(call))
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/call")
        }
        assertThat(noName.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(noName.errorCode()).isEqualTo(-32020)

        // A proxy routing on Mcp-Name must not see a different tool than the one that runs.
        val wrongName = client.rpc(call, raw = true) {
            setBody(withEnvelope(call))
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/call")
            header("Mcp-Name", "slow")
        }
        assertThat(wrongName.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(wrongName.errorCode()).isEqualTo(-32020)
    }

    @Test
    fun `a base64 header value is decoded before comparing`() = mcpTest {
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"x"}}}"""
        val encoded = "=?base64?" + Base64.getEncoder().encodeToString("echo".toByteArray()) + "?="
        val response = client.rpc(call, raw = true) {
            setBody(withEnvelope(call))
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/call")
            header("Mcp-Name", encoded)
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    }

    @Test
    fun `the header version must match the body's`() = mcpTest {
        val body = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2027-03-30","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        val mismatched = client.rpc(body, raw = true) {
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/list")
        }
        assertThat(mismatched.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(mismatched.errorCode()).isEqualTo(-32020)
    }

    @Test
    fun `an unsupported protocol version is 400 with -32022`() = mcpTest {
        val response = client.rpc(list) {
            headers.remove("MCP-Protocol-Version")
            header("MCP-Protocol-Version", "2025-11-25")
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
        val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject["error"]!!.jsonObject
        assertThat(error["code"]!!.jsonPrimitive.int).isEqualTo(-32022)
        assertThat(error["data"].toString()).contains("2026-07-28")
    }

    @Test
    fun `a request without the _meta envelope is 400 with -32602`() = mcpTest {
        val response = client.rpc(list, raw = true) {
            header("MCP-Protocol-Version", TEST_PROTOCOL_VERSION)
            header("Mcp-Method", "tools/list")
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(response.errorCode()).isEqualTo(-32602)
    }

    /** POSTs [body] as a client from before 2026-07-28 does: no envelope, no `Mcp-*` headers. */
    private suspend fun HttpClient.legacyRpc(
        body: String,
        version: String? = null,
        auth: String? = "Bearer $token",
        configure: HttpRequestBuilder.() -> Unit = {},
    ): HttpResponse = rpc(body, auth = auth, raw = true) {
        version?.let { header("MCP-Protocol-Version", it) }
        configure()
    }

    private fun initialize(version: String) =
        """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"$version","capabilities":{"elicitation":{}},"clientInfo":{"name":"Kai 9000","version":"1.0"}}}"""

    private suspend fun HttpResponse.result(): JsonObject =
        Json.parseToJsonElement(bodyAsText()).jsonObject["result"]!!.jsonObject

    @Test
    fun `an older client gets its version, no session, and nothing it can't use`() = mcpTest {
        for (version in McpProtocolImpl.LEGACY_PROTOCOL_VERSIONS) {
            val response = client.legacyRpc(initialize(version))
            assertThat(response.status).isEqualTo(HttpStatusCode.OK)
            assertThat(response.headers["Mcp-Session-Id"]).isNull()
            val result = response.result()
            assertThat(result["protocolVersion"]!!.jsonPrimitive.content).isEqualTo(version)
            assertThat(result["serverInfo"]!!.jsonObject.keys).containsExactly("name", "version")
            assertThat(result["capabilities"].toString()).doesNotContain("true")
        }
        val unknown = client.legacyRpc(initialize("2023-01-01")).result()
        assertThat(unknown["protocolVersion"]!!.jsonPrimitive.content).isEqualTo("2025-11-25")
        val noVersion = client.legacyRpc("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""")
        assertThat(noVersion.errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `an older client lists and calls tools, with and without the version header`() = mcpTest {
        val initialized = client.legacyRpc("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")
        assertThat(initialized.status).isEqualTo(HttpStatusCode.Accepted)
        for (version in listOf(null, "2025-03-26", "2025-06-18", "2025-11-25")) {
            val tools = client.legacyRpc(list, version)
            assertThat(tools.status).isEqualTo(HttpStatusCode.OK)
            assertThat(tools.bodyAsText()).contains("\"echo\"")
            val call = client.legacyRpc(
                """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hi"}}}""",
                version,
            )
            assertThat(call.status).isEqualTo(HttpStatusCode.OK)
            assertThat(call.result()["structuredContent"].toString()).contains("hi")
        }
        val ping = client.legacyRpc("""{"jsonrpc":"2.0","id":3,"method":"ping"}""")
        assertThat(ping.result()).isEmpty()
    }

    @Test
    fun `an older client still needs the token, an allowed origin and JSON`() = mcpTest {
        assertThat(client.legacyRpc(initialize("2024-11-05"), auth = null).status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(client.legacyRpc(list, auth = "Bearer wrong-token-0123456789").status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(client.legacyRpc(list) { header(HttpHeaders.Origin, "https://evil.example") }.status)
            .isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `an older client is never asked anything, even if it can elicit`() = mcpTest {
        client.legacyRpc(initialize("2025-06-18"))
        val response = client.legacyRpc("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ask","arguments":{}}}""", "2025-06-18")
        assertThat(response.result()["structuredContent"].toString()).contains("unsupported")
    }

    @Test
    fun `an older client gets progress as an SSE stream`() = mcpTest {
        val response = client.legacyRpc("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"slow","arguments":{},"_meta":{"progressToken":"p"}}}""") {
            header(HttpHeaders.Accept, "application/json, text/event-stream")
        }
        assertThat(response.headers[HttpHeaders.ContentType]).contains("text/event-stream")
        assertThat(response.bodyAsText()).contains("notifications/progress")
    }

    @Test
    fun `an unknown method keeps status 200 for an older client, to which 404 is a lost session`() = mcpTest {
        for (method in listOf("no/such", "server/discover", "subscriptions/listen")) {
            val response = client.legacyRpc("""{"jsonrpc":"2.0","id":1,"method":"$method"}""", "2025-06-18")
            assertThat(response.status).isEqualTo(HttpStatusCode.OK)
            assertThat(response.errorCode()).isEqualTo(-32601)
        }
        val resource = client.legacyRpc("""{"jsonrpc":"2.0","id":1,"method":"resources/read","params":{"uri":"droidmcp://nope"}}""")
        assertThat(resource.errorCode()).isEqualTo(-32002)
    }

    @Test
    fun `a request naming a method or tool in its headers is never taken for an older client's`() = mcpTest {
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"x"}}}"""
        // Otherwise a proxy could be shown one tool while another runs.
        for ((header, value) in listOf("Mcp-Name" to "slow", "Mcp-Method" to "tools/list")) {
            for (version in listOf(null, "2025-06-18")) {
                val response = client.legacyRpc(call, version) { header(header, value) }
                assertThat(response.status).isEqualTo(HttpStatusCode.BadRequest)
            }
        }
        // A version nobody speaks isn't served as an older one either; the error names both kinds.
        val unknown = client.legacyRpc(list, "2027-01-01")
        assertThat(unknown.status).isEqualTo(HttpStatusCode.BadRequest)
        assertThat(unknown.errorCode()).isEqualTo(-32022)
        assertThat(unknown.bodyAsText()).contains("2026-07-28")
        assertThat(unknown.bodyAsText()).contains("2025-11-25")
    }

    @Test
    fun `an unknown method is 404 with -32601`() = mcpTest {
        val response = client.rpc("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        assertThat(response.status).isEqualTo(HttpStatusCode.NotFound)
        assertThat(response.errorCode()).isEqualTo(-32601)
    }

    @Test
    fun `a notification is 202`() = mcpTest {
        val response = client.rpc("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":5}}""", raw = true)
        assertThat(response.status).isEqualTo(HttpStatusCode.Accepted)
    }

    @Test
    fun `a session id is ignored`() = mcpTest {
        val response = client.rpc(list) { header("Mcp-Session-Id", "left-over-from-2025") }
        assertThat(response.status).isEqualTo(HttpStatusCode.OK)
    }

    @Test
    fun `GET and DELETE are 405`() = mcpTest {
        val get = client.get("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Accept, "text/event-stream")
        }
        assertThat(get.status).isEqualTo(HttpStatusCode.MethodNotAllowed)
        assertThat(get.headers[HttpHeaders.Allow]).isEqualTo("POST")
        val delete = client.delete("/mcp") { header(HttpHeaders.Authorization, "Bearer $token") }
        assertThat(delete.status).isEqualTo(HttpStatusCode.MethodNotAllowed)
    }

    @Test
    fun `server-discover advertises listChanged for tools, resources and prompts`() = mcpTest {
        val response = client.rpc("""{"jsonrpc":"2.0","id":1,"method":"server/discover"}""")
        val capabilities = Json.parseToJsonElement(response.bodyAsText()).jsonObject["result"]!!.jsonObject["capabilities"]!!.jsonObject
        for (kind in listOf("tools", "resources", "prompts")) {
            assertThat(capabilities[kind]!!.jsonObject["listChanged"]!!.jsonPrimitive.content).isEqualTo("true")
        }
        assertThat(capabilities["resources"]!!.jsonObject["subscribe"]!!.jsonPrimitive.content).isEqualTo("true")
    }

    @Test
    fun `constructor rejects a short bearer token`() {
        assertThrows<IllegalArgumentException> {
            HttpTransport(registry = ToolRegistry(), bearerToken = "short")
        }
    }

    private val sseAccept: HttpRequestBuilder.() -> Unit =
        { header(HttpHeaders.Accept, "application/json, text/event-stream") }

    @Test
    fun `progress upgrades a tools-call reply to an SSE stream ending with the result`() = mcpTest {
        val response = client.rpc(
            """{"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"slow","_meta":{"progressToken":"p1"}}}""",
            configure = sseAccept,
        )
        assertThat(response.contentType()?.withoutParameters()).isEqualTo(ContentType.Text.EventStream)
        assertThat(response.headers["X-Accel-Buffering"]).isEqualTo("no")
        val events = response.bodyAsText().lines().filter { it.startsWith("data: ") }.map { it.removePrefix("data: ") }
        assertThat(events).hasSize(3)
        assertThat(events[0]).contains("notifications/progress")
        assertThat(events[0]).contains("\"progressToken\":\"p1\"")
        assertThat(events[0]).contains("\"message\":\"half\"")
        assertThat(events[2]).contains("\"id\":7")
        assertThat(events[2]).contains("done")
    }

    @Test
    fun `without SSE in Accept or without a progress token the reply stays plain JSON`() = mcpTest {
        val noAccept = client.rpc(
            """{"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"slow","_meta":{"progressToken":"p1"}}}""",
        )
        assertThat(noAccept.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
        assertThat(noAccept.bodyAsText()).doesNotContain("notifications/progress")

        val noToken = client.rpc(
            """{"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"slow"}}""",
            configure = sseAccept,
        )
        assertThat(noToken.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
    }

    @Test
    fun `elicit returns null for a client without the capability`() = mcpTest {
        val response = client.rpc("""{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"ask"}}""", configure = sseAccept)
        assertThat(response.bodyAsText()).contains("unsupported")
    }

    @Test
    fun `an elicitation round trip over plain requests`() = mcpTest {
        val elicitation = """{"elicitation":{"form":{}}}"""
        val first = client.rpc("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"ask"}}""", capabilities = elicitation)
        assertThat(first.contentType()?.withoutParameters()).isEqualTo(ContentType.Application.Json)
        val result = Json.parseToJsonElement(first.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertThat(result["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
        val state = result["requestState"]!!.jsonPrimitive.content

        val retry = """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"ask","requestState":"$state",""" +
            """"inputResponses":{"elicitation":{"action":"accept","content":{"colour":"teal"}}}}}"""
        val done = client.rpc(retry, capabilities = elicitation)
        assertThat(done.bodyAsText()).contains("teal")
    }

    @Test
    fun `replacing a client's token drops its pending questions`() {
        val t = transport()
        val oldToken = t.pairClient("laptop")!!
        mcpTest(t) {
            val elicitation = """{"elicitation":{}}"""
            val first = client.rpc("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"ask"}}""", auth = "Bearer $oldToken", capabilities = elicitation)
            val state = Json.parseToJsonElement(first.bodyAsText()).jsonObject["result"]!!.jsonObject["requestState"]!!.jsonPrimitive.content
            val newToken = t.pairClient("laptop")!!
            val retry = """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"ask","requestState":"$state",""" +
                """"inputResponses":{"elicitation":{"action":"accept","content":{"colour":"red"}}}}}"""
            assertThat(client.rpc(retry, auth = "Bearer $newToken", capabilities = elicitation).errorCode()).isEqualTo(-32602)
        }
    }

    @Test
    fun `another client can't answer a pending question`() {
        val t = transport()
        val laptopToken = t.pairClient("laptop")!!
        mcpTest(t) {
            val elicitation = """{"elicitation":{}}"""
            val first = client.rpc("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"ask"}}""", capabilities = elicitation)
            val state = Json.parseToJsonElement(first.bodyAsText()).jsonObject["result"]!!.jsonObject["requestState"]!!.jsonPrimitive.content
            val retry = """{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"ask","requestState":"$state",""" +
                """"inputResponses":{"elicitation":{"action":"accept","content":{"colour":"red"}}}}}"""
            val stolen = client.rpc(retry, auth = "Bearer $laptopToken", capabilities = elicitation)
            assertThat(stolen.errorCode()).isEqualTo(-32602)
            assertThat(client.rpc(retry, capabilities = elicitation).bodyAsText()).contains("red")
        }
    }
}
