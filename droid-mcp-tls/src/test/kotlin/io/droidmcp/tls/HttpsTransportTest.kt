package io.droidmcp.tls

import com.google.common.truth.Truth.assertThat
import io.droidmcp.core.ToolRegistry
import io.droidmcp.core.transport.HttpTransport
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.ServerSocket
import java.nio.file.Path
import java.security.KeyStore
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory

class HttpsTransportTest {

    /**
     * HTTP/1.1 only. On Android, with HTTP/2 on, Netty's ALPN check dropped clients that offer no
     * ALPN (Node's https module, which Claude Code uses with NODE_EXTRA_CA_CERTS, and openssl
     * s_client) right after the handshake. The JVM tolerates those, so the second case checks the
     * cause: the server must not pick h2 even when a client asks for it.
     */
    @Test
    fun `answers over HTTP 1_1 with or without ALPN`(@TempDir dir: Path) {
        val port = ServerSocket(0).use { it.localPort }
        val tls = SelfSignedCert.loadOrCreate(File(dir.toFile(), "tls.p12"), httpsPort = port)
        val token = "t".repeat(32)
        val transport = HttpTransport(ToolRegistry(), bearerToken = token, tls = tls, host = "127.0.0.1")
        transport.start()
        try {
            val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                setCertificateEntry("phone", tls.keyStore.getCertificate(tls.keyAlias))
            }
            val trustManagers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
                .apply { init(trust) }.trustManagers
            val ssl = SSLContext.getInstance("TLS").apply { init(null, trustManagers, null) }

            for (offered in listOf(emptyList(), listOf("h2", "http/1.1"))) {
                val socket = ssl.socketFactory.createSocket("127.0.0.1", port) as SSLSocket
                socket.use {
                    if (offered.isNotEmpty()) {
                        it.sslParameters = it.sslParameters.apply { applicationProtocols = offered.toTypedArray() }
                    }
                    it.soTimeout = 10_000
                    it.startHandshake()
                    assertThat(it.applicationProtocol).isNotEqualTo("h2")
                    it.outputStream.write(
                        "GET /health HTTP/1.1\r\nHost: localhost\r\nAuthorization: Bearer $token\r\nConnection: close\r\n\r\n".toByteArray(),
                    )
                    it.outputStream.flush()
                    val response = it.inputStream.bufferedReader().readText()
                    assertThat(response).startsWith("HTTP/1.1 200")
                    assertThat(response).contains("\"status\":\"ok\"")
                }
            }
        } finally {
            transport.stop()
        }
    }
}
