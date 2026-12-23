package io.droidmcp.core.transport

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.AuditSink
import io.droidmcp.core.ClientToolPolicy
import io.droidmcp.core.FileDownload
import io.droidmcp.core.FileTransfer
import io.droidmcp.core.FileUpload
import io.droidmcp.core.McpTool
import io.droidmcp.core.ToolCallAudit
import io.droidmcp.core.ToolParameter
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.ToolResult
import io.droidmcp.core.UploadTarget
import io.droidmcp.core.canCallTool
import io.droidmcp.core.offerTransfer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch

/** The `/files/{id}` addresses made by [offerTransfer]: who can use them, and what a transfer leaves behind. */
class HttpTransportFilesTest {

    private val token = "test-token-0123456789"
    private val content = ByteArray(300_000) { (it % 251).toByte() }
    private val audits = CopyOnWriteArrayList<ToolCallAudit>()

    /** The [count] first audited transfers called [name]: the server writes one only after the client has its answer. */
    private fun transfers(name: String, count: Int = 1): List<ToolCallAudit> {
        val deadline = System.nanoTime() + 5_000_000_000
        while (audits.count { it.toolName == name } < count && System.nanoTime() < deadline) Thread.sleep(10)
        return audits.filter { it.toolName == name }
    }

    private class Target(val failCommit: Boolean = false) : UploadTarget {
        val bytes = ByteArrayOutputStream()
        var committed = 0
        var aborted = 0
        override fun write(buffer: ByteArray, length: Int) = bytes.write(buffer, 0, length)
        override fun commit(): Map<String, Any?> {
            if (failCommit) error("File already exists")
            committed++
            return mapOf("size_bytes" to bytes.size())
        }
        override fun abort() {
            aborted++
        }
    }

    private var target = Target()

    private inner class Offering(override val name: String, val transfer: () -> FileTransfer) : McpTool {
        override val description = "offers a file"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>): ToolResult {
            val link = offerTransfer(transfer()) ?: return ToolResult.error("no client")
            return ToolResult.success(mapOf("url" to link.url, "can_read" to canCallTool("read_file")))
        }
    }

    private val reader = object : McpTool {
        override val name = "read_file"
        override val description = "reads"
        override val parameters = emptyList<ToolParameter>()
        override suspend fun execute(params: Map<String, Any>) = ToolResult.success(emptyMap())
    }

    private val registry = ToolRegistry().apply {
        register(reader)
        register(Offering("download") {
            FileDownload("a \"b\".bin", content.size.toLong(), "image/png", setOf("read_file"), mapOf("path" to "/x")) { content.inputStream() }
        })
        register(Offering("shrunk") { FileDownload("a.bin", content.size + 5L, "nonsense") { content.inputStream() } })
        register(Offering("gone") { FileDownload("a.bin", 5, "text/plain") { error("File not found") } })
        register(Offering("upload") { FileUpload(1_000_000, setOf("read_file")) { target } })
    }

    private var policy = ClientToolPolicy { _, _ -> true }

    private val transport = HttpTransport(
        registry = registry,
        bearerToken = token,
        auditSink = AuditSink { audits += it },
        clientPolicy = { label, tool -> policy.allows(label, tool) },
    )

    private fun filesTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application { with(transport) { installMcpModule() } }
        block()
    }

    /** Calls [tool] as an older client (no envelope needed) and returns the structured result. */
    private suspend fun ApplicationTestBuilder.call(tool: String, auth: String = token, host: String = "phone.local:8080") =
        client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer $auth")
            header(HttpHeaders.Host, host)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$tool","arguments":{}}}""")
        }.bodyAsText().let { Json.parseToJsonElement(it).jsonObject["result"]!!.jsonObject["structuredContent"]!!.jsonObject }

    private suspend fun ApplicationTestBuilder.link(tool: String, auth: String = token): String =
        call(tool, auth)["url"]!!.jsonPrimitive.content.substringAfter("phone.local:8080")

    private suspend fun ApplicationTestBuilder.fetch(path: String, auth: String? = token) =
        client.get(path) { auth?.let { header(HttpHeaders.Authorization, "Bearer $it") } }

    private suspend fun ApplicationTestBuilder.upload(path: String, bytes: ByteArray, auth: String? = token) =
        client.put(path) {
            auth?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(bytes)
        }

    @Test
    fun `a download sends the whole file, more than once, and is audited`() = filesTest {
        val path = link("download")
        repeat(2) {
            val response = fetch(path)
            assertThat(response.status).isEqualTo(HttpStatusCode.OK)
            assertThat(response.bodyAsBytes()).isEqualTo(content)
            assertThat(response.headers[HttpHeaders.ContentLength]).isEqualTo("300000")
            assertThat(response.headers[HttpHeaders.ContentType]).isEqualTo("image/png")
            assertThat(response.headers[HttpHeaders.ContentDisposition]).startsWith("attachment")
            assertThat(response.headers[HttpHeaders.ContentDisposition]).doesNotContain("\"b\"")
        }
        val transfers = transfers("files/download", count = 2)
        assertThat(transfers).hasSize(2)
        assertThat(transfers.all { it.success && it.argumentsJson == """{"path":"/x"}""" && it.clientLabel == "primary" }).isTrue()
        assertThat(transport.activeTransfers).isEqualTo(0)
    }

    @Test
    fun `a link is nothing without the token, and nothing to another client`() = filesTest {
        val path = link("download")
        val laptop = transport.pairClient("laptop")!!
        assertThat(fetch(path, auth = null).status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(fetch(path, auth = "wrong-token-0123456789").status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(fetch(path, auth = laptop).status).isEqualTo(HttpStatusCode.NotFound)
        assertThat(fetch("/files/unknown").status).isEqualTo(HttpStatusCode.NotFound)
        assertThat(upload(link("upload"), content, auth = null).status).isEqualTo(HttpStatusCode.Unauthorized)
        assertThat(target.bytes.size()).isEqualTo(0)
    }

    @Test
    fun `a web page can't use a link`() = filesTest {
        val path = link("download")
        val response = client.get(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Origin, "https://evil.example")
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `revoking the client, or replacing its token, ends its links`() = filesTest {
        val path = link("download", transport.pairClient("laptop")!!)
        val fresh = transport.pairClient("laptop")!!
        assertThat(fetch(path, fresh).status).isEqualTo(HttpStatusCode.NotFound)
        transport.revokeClient("laptop")
        assertThat(fetch(path, fresh).status).isEqualTo(HttpStatusCode.Unauthorized)
    }

    @Test
    fun `a link stops working when its tool, or one it stands on, is taken away`() = filesTest {
        val path = link("download")
        registry.setToolEnabled("read_file", false)
        assertThat(fetch(path).status).isEqualTo(HttpStatusCode.Forbidden)
        assertThat(call("download")["can_read"]!!.jsonPrimitive.content).isEqualTo("false")
        registry.setToolEnabled("read_file", true)
        assertThat(fetch(path).status).isEqualTo(HttpStatusCode.OK)
        policy = ClientToolPolicy { _, tool -> tool.name != "download" }
        assertThat(fetch(path).status).isEqualTo(HttpStatusCode.Forbidden)
    }

    @Test
    fun `an upload arrives whole, once`() = filesTest {
        val path = link("upload")
        val response = upload(path, content)
        assertThat(response.status).isEqualTo(HttpStatusCode.Created)
        assertThat(response.bodyAsText()).isEqualTo("""{"size_bytes":300000}""")
        assertThat(target.bytes.toByteArray()).isEqualTo(content)
        assertThat(target.committed to target.aborted).isEqualTo(1 to 0)
        assertThat(upload(path, content).status).isEqualTo(HttpStatusCode.NotFound)
        assertThat(transfers("files/upload").last().success).isTrue()
    }

    @Test
    fun `a refused upload leaves nothing and the link can be used again`() = filesTest {
        val path = link("upload")
        assertThat(upload(path, ByteArray(1_000_001)).status).isEqualTo(HttpStatusCode.PayloadTooLarge)
        target = Target(failCommit = true)
        val refused = upload(path, content)
        assertThat(refused.status).isEqualTo(HttpStatusCode.Conflict)
        assertThat(refused.bodyAsText()).contains("already exists")
        assertThat(target.committed to target.aborted).isEqualTo(0 to 1)
        assertThat(transfers("files/upload").last().errorMessage).contains("already exists")
        target = Target()
        assertThat(upload(path, content).status).isEqualTo(HttpStatusCode.Created)
    }

    @Test
    fun `a broken download can be resumed`() = filesTest {
        val path = link("download")
        suspend fun part(range: String, ifRange: String? = null) = client.get(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            header(HttpHeaders.Range, range)
            ifRange?.let { header(HttpHeaders.IfRange, it) }
        }
        val rest = part("bytes=100000-")
        assertThat(rest.status).isEqualTo(HttpStatusCode.PartialContent)
        assertThat(rest.headers[HttpHeaders.ContentRange]).isEqualTo("bytes 100000-299999/300000")
        assertThat(rest.headers[HttpHeaders.ContentLength]).isEqualTo("200000")
        assertThat(rest.bodyAsBytes()).isEqualTo(content.copyOfRange(100_000, 300_000))
        assertThat(part("bytes=5-9").bodyAsBytes()).isEqualTo(content.copyOfRange(5, 10))
        val past = part("bytes=300000-")
        assertThat(past.status).isEqualTo(HttpStatusCode.RequestedRangeNotSatisfiable)
        assertThat(past.headers[HttpHeaders.ContentRange]).isEqualTo("bytes */300000")
        // Several ranges, nonsense, or a condition that can't be checked: the whole file.
        for (whole in listOf(part("bytes=0-1,5-6"), part("lines=1-2"), part("bytes=5-", "\"tag\""))) {
            assertThat(whole.status).isEqualTo(HttpStatusCode.OK)
            assertThat(whole.bodyAsBytes()).isEqualTo(content)
        }
    }

    @Test
    fun `an upload that goes silent is given up`() = filesTest {
        transport.uploadStallMs = 200
        val path = link("upload")
        val silent = ByteChannel(autoFlush = true).apply { writeFully(ByteArray(10)) }
        val response = client.put(path) {
            header(HttpHeaders.Authorization, "Bearer $token")
            setBody(object : OutgoingContent.ReadChannelContent() {
                override val contentLength = 1_000L
                override fun readFrom() = silent
            })
        }
        assertThat(response.status).isEqualTo(HttpStatusCode.Conflict)
        assertThat(response.bodyAsText()).contains("10 of 1000")
        assertThat(target.aborted).isEqualTo(1)
        assertThat(transport.activeTransfers).isEqualTo(0)
        // The link is free for another try.
        transport.uploadStallMs = 60_000
        assertThat(upload(path, content).status).isEqualTo(HttpStatusCode.Created)
        silent.cancel(null)
    }

    @Test
    fun `what was opened for a client that left is closed`() = runBlocking<Unit> {
        val opening = CountDownLatch(1)
        val release = CountDownLatch(1)
        val closed = mutableListOf<String>()
        val job = launch(Dispatchers.Default) {
            openOrClose<String>({ opening.countDown(); release.await(); "file" }) { closed.add(it) }
        }
        withContext(Dispatchers.IO) { opening.await() }
        job.cancel()
        release.countDown()
        job.join()
        assertThat(closed).containsExactly("file")
    }

    @Test
    fun `the wrong method is refused`() = filesTest {
        assertThat(upload(link("download"), content).status).isEqualTo(HttpStatusCode.MethodNotAllowed)
        assertThat(fetch(link("upload")).status).isEqualTo(HttpStatusCode.MethodNotAllowed)
    }

    @Test
    fun `a file that can't be opened any more says so`() = filesTest {
        val response = fetch(link("gone"))
        assertThat(response.status).isEqualTo(HttpStatusCode.Gone)
        assertThat(response.bodyAsText()).contains("File not found")
    }

    @Test
    fun `a file that got shorter never looks complete`() = filesTest {
        val path = link("shrunk")
        val received = runCatching { fetch(path).bodyAsBytes().size }
        assertThat(received.getOrDefault(0)).isLessThan(content.size + 5)
        assertThat(transfers("files/download").last().success).isFalse()
    }

    @Test
    fun `the address follows the Host the client used, unless it isn't a plain host`() = filesTest {
        assertThat(call("download", host = "localhost:18080")["url"]!!.jsonPrimitive.content).startsWith("http://localhost:18080/files/")
        assertThat(call("download", host = "[fe80::1]:8080")["url"]!!.jsonPrimitive.content).startsWith("http://[fe80::1]:8080/files/")
        assertThat(call("download", host = "x';rm -rf ~;'")["url"]!!.jsonPrimitive.content).doesNotContain("rm")
    }

    @Test
    fun `links expire, and a client keeps only its newest`() {
        var now = 0L
        val links = TransferLinks { now }
        fun make(label: String) = links.create(label, "t", FileUpload(1) { target }) { true }
        val first = make("a")
        val other = make("b")
        assertThat(links.find(first.id, "a")).isSameInstanceAs(first)
        repeat(TransferLinks.MAX_PER_CLIENT) { make("a") }
        assertThat(links.find(first.id, "a")).isNull()
        assertThat(links.find(other.id, "b")).isNotNull()
        now = TransferLinks.TTL_MS
        assertThat(links.find(other.id, "b")).isNull()
    }

    @Test
    fun `without an HTTP client there is no link`() = runTest {
        assertThat(registry.executeTool("download", emptyMap()).errorMessage).isEqualTo("no client")
    }
}
