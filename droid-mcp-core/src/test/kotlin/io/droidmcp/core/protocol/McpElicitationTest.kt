package io.droidmcp.core.protocol

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.ElicitationResult
import io.droidmcp.core.McpTool
import io.droidmcp.core.ParameterType
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.elicit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.util.Collections

/** Elicitation as a multi round-trip request (MCP 2026-07-28): `input_required`, then a retry. */
class McpElicitationTest {

    private val elicitation = """{"elicitation":{}}"""

    /** Asks for a name; returns what came back. */
    private val askTool = object : McpTool {
        override val name = "ask"
        override val description = "asks the user"
        override val parameters = listOf(ToolParameter("q", "question", ParameterType.STRING))
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            val answer = elicit(
                "Your name?",
                mapOf("type" to "object", "properties" to mapOf("name" to mapOf("type" to "string"))),
            ) ?: return ToolResult.success(mapOf("action" to "unsupported"))
            return ToolResult.success(mapOf("action" to answer.action.name, "name" to answer.content["name"]))
        }
    }

    /** Asks twice in a row. */
    private val twiceTool = object : McpTool {
        override val name = "twice"
        override val description = "asks two questions"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            val schema = mapOf("type" to "object", "properties" to mapOf("v" to mapOf("type" to "string")))
            val first = elicit("First?", schema)!!
            val second = elicit("Second?", schema)!!
            return ToolResult.success(mapOf("first" to first.content["v"], "second" to second.content["v"]))
        }
    }

    private val audits: MutableList<ToolCallAudit> = Collections.synchronizedList(mutableListOf())
    private val protocol = McpProtocolImpl(
        ToolRegistry().apply {
            register(askTool)
            register(twiceTool)
        },
        auditSink = { audits.add(it) },
    )

    private suspend fun call(raw: String, client: String? = "laptop", capabilities: String = elicitation): JsonObject =
        Json.parseToJsonElement(protocol.send(raw, client, capabilities)).jsonObject

    private fun start(tool: String = "ask", id: Int = 1, arguments: String = """{"q":"x"}"""): String =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$arguments}}"""

    private fun retry(state: String, answer: String?, tool: String = "ask", id: Int = 2, arguments: String = """{"q":"x"}"""): String {
        val responses = answer?.let { ""","inputResponses":{"elicitation":$it}""" }.orEmpty()
        return """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"$tool","arguments":$arguments,"requestState":"$state"$responses}}"""
    }

    private fun JsonObject.result() = this["result"]!!.jsonObject
    private fun JsonObject.state() = result()["requestState"]!!.jsonPrimitive.content
    private fun JsonObject.structured() = result()["structuredContent"]!!.jsonObject
    private fun JsonObject.errorCode() = this["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int

    @Test
    fun `a question comes back as input_required and the retry resumes the tool`() = runBlocking {
        val first = call(start())
        assertThat(first.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
        val request = first.result()["inputRequests"]!!.jsonObject["elicitation"]!!.jsonObject
        assertThat(request["method"]!!.jsonPrimitive.content).isEqualTo("elicitation/create")
        assertThat(request["params"]!!.jsonObject["message"]!!.jsonPrimitive.content).isEqualTo("Your name?")
        assertThat(request["params"]!!.jsonObject["requestedSchema"]!!.jsonObject).containsKey("properties")
        assertThat(audits).isEmpty()

        val done = call(retry(first.state(), """{"action":"accept","content":{"name":"Ada"}}"""))
        assertThat(done["id"]!!.jsonPrimitive.int).isEqualTo(2)
        assertThat(done.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("complete")
        assertThat(done.structured()["action"]!!.jsonPrimitive.content).isEqualTo("ACCEPT")
        assertThat(done.structured()["name"]!!.jsonPrimitive.content).isEqualTo("Ada")
        assertThat(audits.single().success).isTrue()
    }

    @Test
    fun `a decline reaches the tool`() = runBlocking {
        val first = call(start())
        val done = call(retry(first.state(), """{"action":"decline"}"""))
        assertThat(done.structured()["action"]!!.jsonPrimitive.content).isEqualTo(ElicitationResult.Action.DECLINE.name)
    }

    @Test
    fun `a tool can ask several questions, one round trip each`() = runBlocking {
        val first = call(start("twice", arguments = "{}"))
        val second = call(retry(first.state(), """{"action":"accept","content":{"v":"a"}}""", tool = "twice", arguments = "{}"))
        assertThat(second.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
        assertThat(second.state()).isNotEqualTo(first.state())
        val done = call(retry(second.state(), """{"action":"accept","content":{"v":"b"}}""", tool = "twice", id = 3, arguments = "{}"))
        assertThat(done.structured()["first"]!!.jsonPrimitive.content).isEqualTo("a")
        assertThat(done.structured()["second"]!!.jsonPrimitive.content).isEqualTo("b")
    }

    @Test
    fun `without the elicitation capability the tool is told it can't ask`() = runBlocking {
        val done = call(start(), capabilities = "{}")
        assertThat(done.structured()["action"]!!.jsonPrimitive.content).isEqualTo("unsupported")
    }

    @Test
    fun `a client that only declares url mode isn't asked a form`() = runBlocking {
        val done = call(start(), capabilities = """{"elicitation":{"url":{}}}""")
        assertThat(done.structured()["action"]!!.jsonPrimitive.content).isEqualTo("unsupported")
    }

    @Test
    fun `a requestState works once`() = runBlocking {
        val first = call(start())
        val answer = """{"action":"accept","content":{"name":"Ada"}}"""
        call(retry(first.state(), answer))
        assertThat(call(retry(first.state(), answer, id = 3)).errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `another client can't use the requestState, and it stays usable by its owner`() = runBlocking {
        val first = call(start())
        val answer = """{"action":"accept","content":{"name":"Mallory"}}"""
        assertThat(call(retry(first.state(), answer), client = "phone-thief").errorCode()).isEqualTo(-32602)
        val done = call(retry(first.state(), """{"action":"accept","content":{"name":"Ada"}}""", id = 3))
        assertThat(done.structured()["name"]!!.jsonPrimitive.content).isEqualTo("Ada")
    }

    @Test
    fun `a retry must repeat the original arguments`() = runBlocking {
        val first = call(start())
        val swapped = call(retry(first.state(), """{"action":"accept","content":{}}""", arguments = """{"q":"other"}"""))
        assertThat(swapped.errorCode()).isEqualTo(-32602)
        val otherTool = call(retry(first.state(), """{"action":"accept","content":{}}""", tool = "twice"))
        assertThat(otherTool.errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `a retry without the answer asks again`() = runBlocking {
        val first = call(start())
        val again = call(retry(first.state(), answer = null))
        assertThat(again.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
        val done = call(retry(again.state(), """{"action":"accept","content":{"name":"Ada"}}""", id = 3))
        assertThat(done.structured()["name"]!!.jsonPrimitive.content).isEqualTo("Ada")
    }

    @Test
    fun `an unknown requestState or inputResponses without one is -32602`() = runBlocking {
        assertThat(call(retry("made-up", """{"action":"accept"}""")).errorCode()).isEqualTo(-32602)
        val stray = """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"ask","inputResponses":{}}}"""
        assertThat(call(stray).errorCode()).isEqualTo(-32602)
    }

    @Test
    fun `a tool disabled while it waited isn't resumed`() = runBlocking {
        val registry = ToolRegistry().apply { register(askTool) }
        val p = McpProtocolImpl(registry)
        val first = Json.parseToJsonElement(p.send(start(), "laptop", elicitation)).jsonObject
        registry.setToolEnabled("ask", false)
        val retried = Json.parseToJsonElement(p.send(retry(first.state(), """{"action":"accept","content":{"name":"Ada"}}"""), "laptop", elicitation)).jsonObject
        assertThat(retried.result()["isError"]!!.jsonPrimitive.content).isEqualTo("true")
        assertThat(retried.result().toString()).contains("no longer available")
    }

    @Test
    fun `one client can't use up everyone's waiting slots`() = runBlocking {
        val states = (1..8).map { call(start(id = it)).state() }
        assertThat(states.toSet()).hasSize(8)
        // The ninth question from the same client is cancelled at once; the tool still answers.
        val ninth = call(start(id = 9))
        assertThat(ninth.structured()["action"]!!.jsonPrimitive.content).isEqualTo("CANCEL")
        // Another client can still be asked.
        val other = call(start(id = 10), client = "desk")
        assertThat(other.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
    }

    @Test
    fun `abandoning one client's calls leaves the others`() = runBlocking {
        val laptop = call(start())
        val desk = call(start(), client = "desk")
        protocol.abandonWaitingCalls { it == "laptop" }
        assertThat(call(retry(laptop.state(), """{"action":"accept","content":{"name":"x"}}""")).errorCode()).isEqualTo(-32602)
        val done = call(retry(desk.state(), """{"action":"accept","content":{"name":"Desk"}}"""), client = "desk")
        assertThat(done.structured()["name"]!!.jsonPrimitive.content).isEqualTo("Desk")
    }

    @Test
    fun `a tool that times out while waiting frees its slot and its state`() = runBlocking {
        val p = McpProtocolImpl(ToolRegistry(toolTimeoutMs = 300).apply { register(askTool) }, auditSink = { audits.add(it) })
        val first = Json.parseToJsonElement(p.send(start(), "laptop", elicitation)).jsonObject
        withTimeout(5_000) { while (audits.isEmpty()) delay(10) }
        assertThat(audits.single().errorMessage).contains("timed out")
        val late = p.send(retry(first.state(), """{"action":"accept","content":{"name":"Ada"}}"""), "laptop", elicitation)
        assertThat(Json.parseToJsonElement(late).jsonObject.errorCode()).isEqualTo(-32602)
        // All eight of the client's slots are free again.
        repeat(8) { i ->
            val again = Json.parseToJsonElement(p.send(start(id = 10 + i), "laptop", elicitation)).jsonObject
            assertThat(again.result()["resultType"]!!.jsonPrimitive.content).isEqualTo("input_required")
        }
    }

    @Test
    fun `a request whose token died meanwhile can't park a question`() = runBlocking {
        val raw = withEnvelope(start(), elicitation)
        val reply = protocol.handleParsed(Json.parseToJsonElement(raw), "laptop", outbound = null, clientStillValid = { false })
        val done = Json.parseToJsonElement(reply).jsonObject
        assertThat(done.structured()["action"]!!.jsonPrimitive.content).isEqualTo("CANCEL")
    }

    @Test
    fun `stopping abandons waiting calls, and the tool sees a cancel`() = runBlocking {
        val seen = CompletableDeferred<ElicitationResult?>()
        val waiter = object : McpTool {
            override val name = "waiter"
            override val description = "waits"
            override val parameters = emptyList<ToolParameter>()
            override suspend fun execute(params: Map<String, Any>): ToolResult {
                seen.complete(elicit("?", mapOf("type" to "object", "properties" to emptyMap<String, Any>())))
                return ToolResult.success(emptyMap())
            }
        }
        val p = McpProtocolImpl(ToolRegistry().apply { register(waiter) }, auditSink = { audits.add(it) })
        val first = Json.parseToJsonElement(
            p.send("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"waiter"}}""", "laptop", elicitation)
        ).jsonObject
        p.abandonWaitingCalls()
        assertThat(withTimeout(5_000) { seen.await() }!!.action).isEqualTo(ElicitationResult.Action.CANCEL)
        // The tool winds down on its own and its outcome is still audited.
        withTimeout(5_000) { while (audits.isEmpty()) delay(10) }
        assertThat(audits.single().toolName).isEqualTo("waiter")
        val late = p.send(retry(first.state(), """{"action":"accept"}""", tool = "waiter", arguments = "{}"), "laptop", elicitation)
        assertThat(Json.parseToJsonElement(late).jsonObject.errorCode()).isEqualTo(-32602)
    }
}
