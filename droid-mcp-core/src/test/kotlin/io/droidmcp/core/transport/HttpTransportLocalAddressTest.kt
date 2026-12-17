package io.droidmcp.core.transport

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.ToolRegistry
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.TimeUnit

/** `acceptLocalAddress` over a real Netty server: the address a request arrived on decides. */
class HttpTransportLocalAddressTest {

    private val token = "test-token-0123456789"
    private val port = ServerSocket(0).use { it.localPort }
    private var transport: HttpTransport? = null
    private val seen = mutableListOf<String>()

    @AfterEach
    fun tearDown() {
        transport?.stop()
    }

    private fun start(accept: (String) -> Boolean) {
        transport = HttpTransport(
            ToolRegistry(),
            port = port,
            bearerToken = token,
            acceptLocalAddress = { address -> synchronized(seen) { seen += address }; accept(address) },
        ).also { it.start() }
    }

    private fun health(withToken: Boolean = true): Int =
        HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port/health"))
                .apply { if (withToken) header("Authorization", "Bearer $token") }
                .GET().build(),
            HttpResponse.BodyHandlers.discarding(),
        ).statusCode()

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a refused address gets 403 before the token is checked`() {
        start { false }
        assertThat(health()).isEqualTo(403)
        assertThat(health(withToken = false)).isEqualTo(403)
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `an accepted address is served, and the filter sees the local address`() {
        start { it == "127.0.0.1" }
        assertThat(health()).isEqualTo(200)
        assertThat(seen).contains("127.0.0.1")
    }

    @Test
    @Timeout(20, unit = TimeUnit.SECONDS)
    fun `a filter that throws refuses`() {
        start { error("broken") }
        assertThat(health()).isEqualTo(403)
    }
}
