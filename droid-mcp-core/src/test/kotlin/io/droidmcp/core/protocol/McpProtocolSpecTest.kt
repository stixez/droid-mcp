package io.droidmcp.core.protocol

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.McpTool
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicInteger

/** JSON-RPC 2.0 / MCP spec-compliance cases for [McpProtocolImpl]. */
class McpProtocolSpecTest {

    private val echoTool = object : McpTool {
        override val name = "echo"
        override val description = "Echoes input"
        override val parameters = listOf(
            ToolParameter("message", "The message", ParameterType.STRING, required = true),
            ToolParameter("tags", "Tags", ParameterType.ARRAY, itemsType = ParameterType.STRING),
        )
        override suspend fun execute(params: Map<String, Any>): ToolResult =
            ToolResult.success(mapOf("echo" to params["message"]))
    }

    private val writeTool = object : McpTool {
        override val name = "write_thing"
        override val description = "mutates"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult = ToolResult.success(mapOf())
    }

    private val typedTool = object : McpTool {
        override val name = "typed"
        override val description = "has an output schema"
        override val parameters = emptyList<ToolParameter>()
        override val annotations = ToolAnnotations(readOnlyHint = true, title = "Typed tool")
        override val outputSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("count" to mapOf("type" to "integer")),
            "required" to listOf("count"),
        )
        override suspend fun execute(params: Map<String, Any>): ToolResult = ToolResult.success(mapOf("count" to 1))
    }

    private val imageTool = object : McpTool {
        override val name = "snap"
        override val description = "returns an image"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult =
            ToolResult.success(mapOf("width" to 2, "image_base64" to "iVBORw0KGgo=")).withImage("image_base64", "image/png")
    }

    private val registry = ToolRegistry().apply {
        register(echoTool)
        register(writeTool)
        register(typedTool)
        register(imageTool)
    }
    private val protocol = McpProtocolImpl(registry)

    private suspend fun call(raw: String): JsonObject =
        Json.parseToJsonElement(protocol.send(raw)).jsonObject

    private fun JsonObject.errorCode(): Int? = this["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int

    @Test
    fun `a legacy initialize is told which versions the server speaks`() = runTest {
        val raw = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{}}}"""
        val r = Json.parseToJsonElement(protocol.handleMessage(raw)).jsonObject
        assertThat(r.errorCode()).isEqualTo(-32022)
        val data = r["error"]!!.jsonObject["data"]!!.jsonObject
        assertThat(data["supported"]!!.jsonArray.map { it.jsonPrimitive.content }).containsExactly("2026-07-28")
        assertThat(data["requested"]!!.jsonPrimitive.content).isEqualTo("2025-06-18")
    }

    @Test
    fun `a request without the _meta envelope is -32602`() = runTest {
        val r = Json.parseToJsonElement(protocol.handleMessage("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")).jsonObject
        assertThat(r.errorCode()).isEqualTo(-32602)
        assertThat(r["id"]!!.jsonPrimitive.content).isEqualTo("1")
        val noCapabilities = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28"}}}"""
        assertThat(Json.parseToJsonElement(protocol.handleMessage(noCapabilities)).jsonObject.errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `an unsupported protocol version is -32022 naming the supported ones`() = runTest {
        val raw = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"2025-11-25","io.modelcontextprotocol/clientCapabilities":{}}}}"""
        val r = Json.parseToJsonElement(protocol.handleMessage(raw)).jsonObject
        assertThat(r.errorCode()).isEqualTo(-32022)
        assertThat(r["error"]!!.jsonObject["data"]!!.jsonObject["requested"]!!.jsonPrimitive.content).isEqualTo("2025-11-25")
    }

    @Test
    fun `server-discover describes the server and can be cached`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":1,"method":"server/discover"}""")["result"]!!.jsonObject
        assertThat(r["resultType"]!!.jsonPrimitive.content).isEqualTo("complete")
        assertThat(r["supportedVersions"]!!.jsonArray.map { it.jsonPrimitive.content }).containsExactly("2026-07-28")
        val caps = r["capabilities"]!!.jsonObject
        assertThat(caps.keys).containsAtLeast("tools", "resources", "prompts", "completions")
        assertThat(r["ttlMs"]!!.jsonPrimitive.long).isAtLeast(0L)
        assertThat(r["cacheScope"]!!.jsonPrimitive.content).isEqualTo("private")
        assertThat(r["_meta"]!!.jsonObject["io.modelcontextprotocol/serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            .isEqualTo("droid-mcp")
    }

    @Test
    fun `every result carries resultType and serverInfo, and lists carry caching hints`() = runTest {
        val list = call("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")["result"]!!.jsonObject
        assertThat(list["resultType"]!!.jsonPrimitive.content).isEqualTo("complete")
        assertThat(list["cacheScope"]!!.jsonPrimitive.content).isEqualTo("private")
        assertThat(list).containsKey("ttlMs")
        val callResult = call("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hi"}}}""")["result"]!!.jsonObject
        assertThat(callResult["resultType"]!!.jsonPrimitive.content).isEqualTo("complete")
        assertThat(callResult["_meta"]!!.jsonObject).containsKey("io.modelcontextprotocol/serverInfo")
        assertThat(callResult).doesNotContainKey("ttlMs")
    }

    @Test
    fun `unknown notifications get no response`() = runTest {
        assertThat(protocol.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":3}}""")).isEmpty()
        assertThat(protocol.send("""{"jsonrpc":"2.0","method":"notifications/initialized"}""")).isEmpty()
    }

    @Test
    fun `a tools-call without id is treated as a notification and not executed`() = runTest {
        val recorded = mutableListOf<ToolCallAudit>()
        val audited = McpProtocolImpl(registry, auditSink = { recorded.add(it) })
        val response = audited.send("""{"jsonrpc":"2.0","method":"tools/call","params":{"name":"echo","arguments":{"message":"x"}}}""")
        assertThat(response).isEmpty()
        assertThat(recorded).isEmpty()
    }

    @Test
    fun `tools-list comes in the same order however tools were registered`() = runTest {
        val names = listOf("zeta", "alpha", "mid")
        fun registryOf(order: List<String>) = ToolRegistry().apply {
            order.forEach { n ->
                register(object : McpTool {
                    override val name = n
                    override val description = "d"
                    override val parameters = emptyList<ToolParameter>()
                    override suspend fun execute(params: Map<String, Any>) = ToolResult.success(mapOf())
                })
            }
        }
        suspend fun listed(order: List<String>) = Json.parseToJsonElement(
            McpProtocolImpl(registryOf(order)).send("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
        ).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertThat(listed(names)).containsExactly("alpha", "mid", "zeta").inOrder()
        assertThat(listed(names.reversed())).containsExactly("alpha", "mid", "zeta").inOrder()
    }

    @Test
    fun `client responses are invalid requests`() = runTest {
        // The server never sends requests, so nothing can be a response to one.
        assertThat(call("""{"jsonrpc":"2.0","id":9,"result":{}}""").errorCode()).isEqualTo(-32600)
    }

    @Test
    fun `parse error has code -32700 and null id`() = runTest {
        val r = call("""{not json""")
        assertThat(r.errorCode()).isEqualTo(-32700)
        assertThat(r["id"]).isEqualTo(JsonNull)
    }

    @Test
    fun `batch arrays are rejected as invalid requests`() = runTest {
        val r = call("""[{"jsonrpc":"2.0","id":1,"method":"ping"}]""")
        assertThat(r.errorCode()).isEqualTo(-32600)
    }

    @Test
    fun `non-object json is an invalid request`() = runTest {
        assertThat(call("42").errorCode()).isEqualTo(-32600)
    }

    @Test
    fun `wrong jsonrpc version is an invalid request keeping the id`() = runTest {
        val r = call("""{"jsonrpc":"1.0","id":7,"method":"ping"}""")
        assertThat(r.errorCode()).isEqualTo(-32600)
        assertThat(r["id"]!!.jsonPrimitive.content).isEqualTo("7")
    }

    @Test
    fun `non-object params is -32602 keeping the id`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":"abc","method":"tools/call","params":[]}""")
        assertThat(r.errorCode()).isEqualTo(-32602)
        assertThat(r["id"]!!.jsonPrimitive.content).isEqualTo("abc")
    }

    @Test
    fun `non-object arguments is -32602`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"echo","arguments":"x"}}""")
        assertThat(r.errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `non-string tool name is -32602`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":{}}}""")
        assertThat(r.errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `ping is gone in 2026-07-28`() = runTest {
        assertThat(call("""{"jsonrpc":"2.0","id":5,"method":"ping"}""").errorCode()).isEqualTo(-32601)
    }

    @Test
    fun `successful tool call carries structuredContent`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"echo","arguments":{"message":"hi"}}}""")
        val structured = r["result"]!!.jsonObject["structuredContent"]!!.jsonObject
        assertThat(structured["echo"]!!.jsonPrimitive.content).isEqualTo("hi")
    }

    @Test
    fun `array parameters advertise an items schema`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":8,"method":"tools/list"}""")
        val echo = r["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
            .first { it["name"]!!.jsonPrimitive.content == "echo" }
        val tags = echo["inputSchema"]!!.jsonObject["properties"]!!.jsonObject["tags"]!!.jsonObject
        assertThat(tags["items"]!!.jsonObject["type"]!!.jsonPrimitive.content).isEqualTo("string")
    }

    @Test
    fun `read-only rejections are audited`() = runTest {
        val recorded = mutableListOf<ToolCallAudit>()
        val readOnly = McpProtocolImpl(registry, readOnly = true, auditSink = { recorded.add(it) })
        readOnly.send("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"write_thing"}}""", "laptop")
        assertThat(recorded.single().success).isFalse()
        assertThat(recorded.single().clientLabel).isEqualTo("laptop")
    }

    @Test
    fun `annotation title is surfaced as the top-level tool title`() = runTest {
        val titled = object : McpTool {
            override val name = "titled"
            override val description = "d"
            override val parameters = emptyList<ToolParameter>()
            override val annotations = ToolAnnotations(title = "Nice Title")
            override suspend fun execute(params: Map<String, Any>) = ToolResult.success(mapOf())
        }
        registry.register(titled)
        val r = call("""{"jsonrpc":"2.0","id":8,"method":"tools/list"}""")
        val tool = r["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
            .first { it["name"]!!.jsonPrimitive.content == "titled" }
        assertThat(tool["title"]!!.jsonPrimitive.content).isEqualTo("Nice Title")
    }

    @Test
    fun `tools-list carries title and outputSchema when declared`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":20,"method":"tools/list"}""")
        val tools = r["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }
        val typed = tools.first { it["name"]!!.jsonPrimitive.content == "typed" }
        assertThat(typed["title"]!!.jsonPrimitive.content).isEqualTo("Typed tool")
        val out = typed["outputSchema"]!!.jsonObject
        assertThat(out["type"]!!.jsonPrimitive.content).isEqualTo("object")
        assertThat(out["required"]!!.jsonArray.map { it.jsonPrimitive.content }).containsExactly("count")
        val echo = tools.first { it["name"]!!.jsonPrimitive.content == "echo" }
        assertThat(echo).doesNotContainKey("outputSchema")
    }

    @Test
    fun `images travel once as image content blocks`() = runTest {
        val r = call("""{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"snap"}}""")["result"]!!.jsonObject
        val content = r["content"]!!.jsonArray.map { it.jsonObject }
        assertThat(content.map { it["type"]!!.jsonPrimitive.content }).containsExactly("text", "image").inOrder()
        val image = content[1]
        assertThat(image["data"]!!.jsonPrimitive.content).isEqualTo("iVBORw0KGgo=")
        assertThat(image["mimeType"]!!.jsonPrimitive.content).isEqualTo("image/png")
        // The base64 is not duplicated in the JSON text or structuredContent.
        assertThat(content[0]["text"]!!.jsonPrimitive.content).doesNotContain("iVBORw0KGgo=")
        val structured = r["structuredContent"]!!.jsonObject
        assertThat(structured).doesNotContainKey("image_base64")
        assertThat(structured["width"]!!.jsonPrimitive.int).isEqualTo(2)
    }

    @Test
    fun `notifications-cancelled stops only the caller's own in-flight call`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val hang = object : McpTool {
            override val name = "hang"
            override val description = "never finishes"
            override val parameters = emptyList<ToolParameter>()
            override suspend fun execute(params: Map<String, Any>): ToolResult {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    stopped.complete(Unit)
                }
            }
        }
        val p = McpProtocolImpl(ToolRegistry().apply { register(hang) })
        val response = async(Dispatchers.Default) {
            p.send("""{"jsonrpc":"2.0","id":"r1","method":"tools/call","params":{"name":"hang"}}""", "alice")
        }
        withTimeout(5_000) { started.await() }

        val cancel = """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"r1"}}"""
        assertThat(p.send(cancel, "bob")).isEmpty()
        delay(200)
        assertThat(response.isActive).isTrue()

        assertThat(p.send(cancel, "alice")).isEmpty()
        assertThat(withTimeout(5_000) { response.await() }).isEmpty()
        withTimeout(5_000) { stopped.await() }
    }

    @Test
    fun `a cancel naming an id two of the client's calls share cancels neither`() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val running = AtomicInteger()
        val wait = object : McpTool {
            override val name = "wait"
            override val description = "waits for release"
            override val parameters = emptyList<ToolParameter>()
            override suspend fun execute(params: Map<String, Any>): ToolResult {
                running.incrementAndGet()
                release.await()
                return ToolResult.success(mapOf("done" to true))
            }
        }
        val p = McpProtocolImpl(ToolRegistry().apply { register(wait) })
        // Two computers on the same token, both numbering from 1.
        val request = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"wait"}}"""
        val first = async(Dispatchers.Default) { p.send(request, "primary") }
        val second = async(Dispatchers.Default) { p.send(request, "primary") }
        withTimeout(5_000) { while (running.get() < 2) delay(10) }

        p.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":1}}""", "primary")
        delay(200)
        release.complete(Unit)
        assertThat(withTimeout(5_000) { first.await() }).contains("\"done\":true")
        assertThat(withTimeout(5_000) { second.await() }).contains("\"done\":true")
    }
}
