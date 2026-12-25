package io.droidmcp.core.transport

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.BrowserPairing
import io.droidmcp.core.BrowserPairing.Snippet
import io.droidmcp.core.ToolRegistry
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class BrowserPairingTest {

    private var time = 0L
    private val pairing = BrowserPairing { time }
    private val grant = listOf(Snippet("Claude Code", "claude mcp add </script> \"x\""))

    private fun pairingTest(tls: TlsConfig? = null, accept: (String) -> Boolean = { true }, block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val transport = HttpTransport(ToolRegistry(), bearerToken = "test-token-0123456789", tls = tls, acceptLocalAddress = accept)
        transport.browserPairing = pairing
        application { with(transport) { installMcpModule() } }
        block()
    }

    private suspend fun HttpClient.pair(
        path: String = "/pair",
        host: String = "192.168.1.5:8080",
        origin: String? = "http://$host",
        ticket: String? = null,
    ): HttpResponse = post(path) {
        header(HttpHeaders.Host, host)
        origin?.let { header(HttpHeaders.Origin, it) }
        ticket?.let { header("Pairing-Ticket", it) }
    }

    private suspend fun HttpResponse.json() = Json.parseToJsonElement(bodyAsText()).jsonObject

    // ---- Over HTTP

    @Test
    fun `nothing is there until the user opens it, nor after`() = pairingTest {
        suspend fun statuses() = listOf(client.get("/"), client.pair(), client.pair("/pair/answer", ticket = "x")).map { it.status.value }
        assertThat(statuses()).containsExactly(404, 404, 404)
        pairing.open()
        assertThat(client.get("/").status.value).isEqualTo(200)
        assertThat(client.pair().status.value).isEqualTo(200)
        time += BrowserPairing.DEFAULT_WINDOW_MILLIS
        assertThat(statuses()).containsExactly(404, 404, 404)
        assertThat(pairing.requests.value).isEmpty()
        // The rest still needs the token.
        pairing.open()
        assertThat(client.get("/health").status.value).isEqualTo(401)
    }

    @Test
    fun `the approved page gets the commands, once`() = pairingTest {
        pairing.open()
        val asked = client.pair().json()
        val ticket = asked["ticket"]!!.jsonPrimitive.content
        val request = pairing.requests.value.single()
        assertThat(asked["code"]!!.jsonPrimitive.content).isEqualTo(request.code)
        assertThat(request.code).matches("\\d{6}")
        assertThat(request.host to request.port).isEqualTo("192.168.1.5" to 8080)
        assertThat(client.pair("/pair/answer", ticket = ticket).bodyAsText()).isEqualTo("{}")

        assertThat(pairing.approve(request.id) { grant }).isTrue()
        // Neither a guess nor the id the phone knows it by gets them.
        assertThat(client.pair("/pair/answer", ticket = request.id).status.value).isEqualTo(404)
        assertThat(client.pair("/pair/answer").status.value).isEqualTo(404)
        val answer = client.pair("/pair/answer", ticket = ticket)
        assertThat(answer.headers[HttpHeaders.CacheControl]).isEqualTo("no-store")
        val snippet = answer.json()["snippets"]!!.jsonArray.single().jsonObject
        assertThat(snippet["text"]!!.jsonPrimitive.content).isEqualTo(grant.single().text)
        assertThat(client.pair("/pair/answer", ticket = ticket).status.value).isEqualTo(404)
        assertThat(client.get("/").status.value).isEqualTo(404)
    }

    @Test
    fun `only the page itself may ask`() = pairingTest {
        pairing.open()
        assertThat(client.pair(origin = null).status.value).isEqualTo(403)
        assertThat(client.pair(origin = "null").status.value).isEqualTo(403)
        assertThat(client.pair(origin = "http://evil.example").status.value).isEqualTo(403)
        assertThat(client.pair(origin = "https://192.168.1.5:8080").status.value).isEqualTo(403)
        // A name pointed at the phone: origin and host agree, but it's a website's.
        assertThat(client.pair(host = "evil.example:8080").status.value).isEqualTo(403)
        assertThat(client.pair(host = "evil.example.local.evil.example").status.value).isEqualTo(403)
        assertThat(pairing.requests.value).isEmpty()
        listOf("localhost:9090", "[fe80::1]:8080", "droid-mcp.local:8080", "10.0.0.2").forEach { host ->
            assertThat(client.pair(host = host).status.value).isEqualTo(200)
        }
        assertThat(pairing.requests.value.last().port).isEqualTo(80)
    }

    @Test
    fun `not over HTTPS, nor on a refused address`() {
        pairing.open()
        pairingTest(tls = mockk(relaxed = true)) {
            assertThat(client.get("/").status.value).isEqualTo(404)
            assertThat(client.pair().status.value).isEqualTo(404)
        }
        pairingTest(accept = { false }) {
            assertThat(client.get("/").status.value).isEqualTo(403)
            assertThat(client.pair().status.value).isEqualTo(403)
        }
    }

    @Test
    fun `the page is locked down and escapes its words`() = pairingTest {
        pairing.open(BrowserPairing.PageText(language = "hr", title = "A <b>\"&"))
        val page = client.get("/")
        val html = page.bodyAsText()
        assertThat(html).contains("<html lang=\"hr\">")
        assertThat(html).contains("<h1>A &lt;b&gt;&quot;&amp;</h1>")
        val nonce = Regex("script nonce=\"([^\"]+)\"").find(html)!!.groupValues[1]
        assertThat(page.headers["Content-Security-Policy"]).contains("default-src 'none'; style-src 'nonce-$nonce'; script-src 'nonce-$nonce'")
        assertThat(client.get("/").bodyAsText()).doesNotContain(nonce)
    }

    // ---- The rules

    @Test
    fun `a yes for one is a no for the others`() = runTest {
        pairing.open()
        val (mine, _) = pairing.ask("10.0.0.2", "h", 1)!!
        val (other, _) = pairing.ask("10.0.0.3", "h", 1)!!
        val first = pairing.requests.value.first()
        pairing.approve(first.id) {
            // While the token is being made: nobody else gets in, and the page still waits.
            assertThat(pairing.ask("10.0.0.4", "h", 1)).isNull()
            assertThat(pairing.pageText()).isNull()
            assertThat(pairing.answer(mine)).isEqualTo(BrowserPairing.Answer.Wait)
            grant
        }
        assertThat(pairing.requests.value).isEmpty()
        assertThat(pairing.answer(other)).isEqualTo(BrowserPairing.Answer.No)
        assertThat(pairing.answer(mine)).isInstanceOf(BrowserPairing.Answer.Yes::class.java)
    }

    @Test
    fun `refusing one leaves the others`() {
        pairing.open()
        val (a, _) = pairing.ask("10.0.0.2", "h", 1)!!
        val (b, _) = pairing.ask("10.0.0.3", "h", 1)!!
        pairing.refuse(pairing.requests.value.first().id)
        assertThat(pairing.answer(a)).isEqualTo(BrowserPairing.Answer.No)
        assertThat(pairing.answer(b)).isEqualTo(BrowserPairing.Answer.Wait)
    }

    @Test
    fun `no token is made for a page that has gone`() = runTest {
        pairing.open()
        pairing.ask("10.0.0.2", "h", 1)
        val old = pairing.requests.value.single()
        // Reloaded: the new page replaces the old one.
        pairing.ask("10.0.0.2", "h", 1)
        assertThat(pairing.requests.value.single().id).isNotEqualTo(old.id)
        assertThat(pairing.approve(old.id) { error("not called") }).isFalse()
        val current = pairing.requests.value.single()
        time += BrowserPairing.DEFAULT_WINDOW_MILLIS
        assertThat(pairing.approve(current.id) { error("not called") }).isFalse()
    }

    @Test
    fun `few pages at once, and few in all`() {
        pairing.open()
        repeat(BrowserPairing.MAX_WAITING) { assertThat(pairing.ask("10.0.0.$it", "h", 1)).isNotNull() }
        assertThat(pairing.ask("10.0.0.99", "h", 1)).isNull()
        repeat(BrowserPairing.MAX_ASKED - BrowserPairing.MAX_WAITING) { assertThat(pairing.ask("10.0.0.1", "h", 1)).isNotNull() }
        assertThat(pairing.ask("10.0.0.1", "h", 1)).isNull()
        pairing.open()
        assertThat(pairing.ask("10.0.0.1", "h", 1)).isNotNull()
    }

    @Test
    fun `a yes in the last second still reaches the page, and a failure ends it`() = runTest {
        pairing.open(durationMillis = 1_000)
        val (ticket, _) = pairing.ask("10.0.0.2", "h", 1)!!
        time = 999
        pairing.approve(pairing.requests.value.single().id) {
            // The time runs out while the token is being made, and the page asks meanwhile.
            time = 5_000
            assertThat(pairing.answer(ticket)).isEqualTo(BrowserPairing.Answer.Wait)
            grant
        }
        time = 30_000
        assertThat(pairing.answer(ticket)).isInstanceOf(BrowserPairing.Answer.Yes::class.java)

        pairing.open()
        val (again, _) = pairing.ask("10.0.0.2", "h", 1)!!
        val id = pairing.requests.value.single().id
        assertThrows<IllegalStateException> { pairing.approve(id) { error("disk full") } }
        assertThat(pairing.answer(again)).isEqualTo(BrowserPairing.Answer.No)
    }
}
