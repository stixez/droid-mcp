package io.droidmcp.core.protocol

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.AuditSink
import io.droidmcp.core.ClientToolPolicy
import io.droidmcp.core.DroidMcp
import io.droidmcp.core.McpPrompt
import io.droidmcp.core.McpResource
import io.droidmcp.core.McpResourceTemplate
import io.droidmcp.core.McpTool
import io.droidmcp.core.PromptRegistry
import io.droidmcp.core.PromptResult
import io.droidmcp.core.ResourceContents
import io.droidmcp.core.ResourceProvider
import io.droidmcp.core.ResourceRegistry
import io.droidmcp.core.ToolAnnotations
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test

/** [ClientToolPolicy] in [McpProtocolImpl]: each client sees and calls only what it's allowed. */
class ClientToolPolicyTest {

    private var ran = mutableListOf<String>()

    private fun tool(name: String, readOnly: Boolean = true) = object : McpTool {
        override val name = name
        override val description = name
        override val parameters = emptyList<ToolParameter>()
        override val annotations = ToolAnnotations(readOnlyHint = readOnly)
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            ran += name
            return ToolResult.success(emptyMap())
        }
    }

    private class Notes : ResourceProvider {
        override val requiredTools = setOf("read_notes")
        override val templates = listOf(McpResourceTemplate("note://{n}", "note"))
        override suspend fun list() = listOf(McpResource("note://1", "note-1"))
        override fun handles(uri: String) = uri.startsWith("note://")
        override suspend fun read(uri: String) = listOf(ResourceContents.Text(uri, "secret"))
    }

    private val notesPrompt = object : McpPrompt {
        override val name = "summarise_notes"
        override val description = "needs read_notes"
        override val requiredTools = setOf("read_notes")
        override suspend fun render(arguments: Map<String, String>) = PromptResult(emptyList())
    }

    private val audits = mutableListOf<ToolCallAudit>()

    /** "laptop" may only use read_notes; everyone else gets everything. */
    private val laptopReadsNotes = ClientToolPolicy { label, tool -> label != "laptop" || tool.name == "read_notes" }

    private fun protocol(policy: ClientToolPolicy? = laptopReadsNotes) = McpProtocolImpl(
        ToolRegistry().apply { register(tool("read_notes")); register(tool("send_message", readOnly = false)) },
        auditSink = AuditSink { audits += it },
        resources = ResourceRegistry().apply { register(Notes()) },
        prompts = PromptRegistry().apply { register(notesPrompt) },
        clientPolicy = policy,
    )

    private suspend fun McpProtocolImpl.call(method: String, client: String?, params: String = "{}"): JsonObject =
        Json.parseToJsonElement(handleMessage("""{"jsonrpc":"2.0","id":1,"method":"$method","params":$params}""", client)).jsonObject

    private fun JsonObject.toolNames() = this["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }

    @Test
    fun `tools list shows each client only its allowed tools`() = runTest {
        val p = protocol()
        assertThat(p.call("tools/list", "laptop").toolNames()).containsExactly("read_notes")
        assertThat(p.call("tools/list", "desktop").toolNames()).containsExactly("read_notes", "send_message")
    }

    @Test
    fun `calling a tool that isn't allowed is refused, audited and never runs`() = runTest {
        val p = protocol()
        val result = p.call("tools/call", "laptop", """{"name":"send_message","arguments":{}}""")["result"]!!.jsonObject
        assertThat(result["isError"]!!.jsonPrimitive.boolean).isTrue()
        assertThat(result.toString()).contains("not available to this client")
        assertThat(ran).isEmpty()
        assertThat(audits.single().errorMessage).startsWith(McpProtocolImpl.TOOL_NOT_ALLOWED)
        assertThat(audits.single().clientLabel).isEqualTo("laptop")
    }

    @Test
    fun `an allowed tool runs`() = runTest {
        val p = protocol()
        val result = p.call("tools/call", "laptop", """{"name":"read_notes","arguments":{}}""")["result"]!!.jsonObject
        assertThat(result["isError"]!!.jsonPrimitive.boolean).isFalse()
        assertThat(ran).containsExactly("read_notes")
    }

    @Test
    fun `resources and prompts follow the tools they need`() = runTest {
        val strict = protocol(ClientToolPolicy { label, _ -> label != "laptop" })
        assertThat(strict.call("resources/list", "laptop")["result"]!!.jsonObject["resources"]!!.jsonArray).isEmpty()
        assertThat(strict.call("resources/templates/list", "laptop")["result"]!!.jsonObject["resourceTemplates"]!!.jsonArray).isEmpty()
        assertThat(strict.call("prompts/list", "laptop")["result"]!!.jsonObject["prompts"]!!.jsonArray).isEmpty()
        val read = strict.call("resources/read", "laptop", """{"uri":"note://1"}""")["error"]!!.jsonObject
        assertThat(read["code"]!!.jsonPrimitive.int).isEqualTo(-32002)
        val prompt = strict.call("prompts/get", "laptop", """{"name":"summarise_notes"}""")["error"]!!.jsonObject
        assertThat(prompt["code"]!!.jsonPrimitive.int).isEqualTo(-32602)

        assertThat(strict.call("resources/list", "desktop")["result"]!!.jsonObject["resources"]!!.jsonArray).hasSize(1)
        assertThat(strict.call("prompts/list", "desktop")["result"]!!.jsonObject["prompts"]!!.jsonArray).hasSize(1)
    }

    @Test
    fun `in-process calls have no client and are never restricted`() = runTest {
        val p = protocol(ClientToolPolicy { _, _ -> false })
        assertThat(p.call("tools/list", null).toolNames()).containsExactly("read_notes", "send_message")
    }

    @Test
    fun `a policy that throws allows nothing`() = runTest {
        val p = protocol(ClientToolPolicy { _, _ -> error("broken") })
        assertThat(p.call("tools/list", "laptop").toolNames()).isEmpty()
        p.call("tools/call", "laptop", """{"name":"read_notes","arguments":{}}""")
        assertThat(ran).isEmpty()
    }

    @Test
    fun `answers can change between requests`() = runTest {
        var allowed = setOf("read_notes")
        val p = protocol(ClientToolPolicy { _, tool -> tool.name in allowed })
        assertThat(p.call("tools/list", "laptop").toolNames()).containsExactly("read_notes")
        allowed = setOf("send_message")
        assertThat(p.call("tools/list", "laptop").toolNames()).containsExactly("send_message")
    }

    @Test
    fun `clientAccessChanged tells registry listeners`() {
        val server = DroidMcp.builder()
            .addTool(tool("read_notes"))
            .restrictClientTools { _, _ -> true }
            .build()
        // The in-process transport ignores the policy; this only checks the builder accepts it and
        // that the change signal doesn't throw without an HTTP server.
        server.clientAccessChanged()
        assertThat(server.listTools().map { it.name }).containsExactly("read_notes")
    }
}
