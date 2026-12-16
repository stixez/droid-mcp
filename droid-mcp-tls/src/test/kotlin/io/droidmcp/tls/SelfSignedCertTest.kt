package io.droidmcp.tls

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.security.UnrecoverableKeyException
import java.security.cert.X509Certificate
import java.nio.file.Path

class SelfSignedCertTest {

    @Test
    fun `creates a loadable keystore with a self-signed cert`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        val config = SelfSignedCert.loadOrCreate(file, httpsPort = 9443)

        assertThat(file.exists()).isTrue()
        assertThat(config.httpsPort).isEqualTo(9443)
        val cert = config.keyStore.getCertificate(config.keyAlias) as X509Certificate
        assertThat(cert.subjectX500Principal.name).contains("droid-mcp")
        // self-signed: issuer == subject
        assertThat(cert.issuerX500Principal).isEqualTo(cert.subjectX500Principal)
        // private key is present and recoverable with the configured password
        assertThat(config.keyStore.getKey(config.keyAlias, config.keyStorePassword)).isNotNull()
    }

    @Test
    fun `fingerprint is colon-hex SHA-256 and stable across reload`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        val first = SelfSignedCert.loadOrCreate(file)
        val fingerprint = first.certFingerprintSha256

        // 32 bytes -> 32 hex pairs joined by 31 colons
        assertThat(fingerprint.split(":")).hasSize(32)
        assertThat(fingerprint).matches("([0-9A-F]{2}:){31}[0-9A-F]{2}")

        // reloading the persisted keystore yields the same cert + fingerprint
        val reloaded = SelfSignedCert.loadOrCreate(file)
        assertThat(reloaded.certFingerprintSha256).isEqualTo(fingerprint)
    }

    @Test
    fun `regenerating into a fresh file yields a different cert`(@TempDir dir: Path) {
        val a = SelfSignedCert.loadOrCreate(File(dir.toFile(), "a.p12"))
        val b = SelfSignedCert.loadOrCreate(File(dir.toFile(), "b.p12"))
        assertThat(a.certFingerprintSha256).isNotEqualTo(b.certFingerprintSha256)
    }

    @Test
    fun `corrupted keystore file is regenerated instead of throwing`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "corrupt.p12")
        file.writeBytes(byteArrayOf(1, 2, 3, 4)) // not a valid PKCS12 file

        val config = SelfSignedCert.loadOrCreate(file)

        assertThat(file.exists()).isTrue()
        val cert = config.keyStore.getCertificate(config.keyAlias) as X509Certificate
        assertThat(cert.subjectX500Principal.name).contains("droid-mcp")
    }

    @Test
    fun `wrong password throws instead of silently regenerating`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        val original = SelfSignedCert.loadOrCreate(file, password = "right-pass".toCharArray())
        val before = file.readBytes()

        assertThrows<IOException> { SelfSignedCert.loadOrCreate(file, password = "wrong-pass".toCharArray()) }

        assertThat(file.readBytes()).isEqualTo(before)
        assertThat(SelfSignedCert.loadOrCreate(file, password = "right-pass".toCharArray()).certFingerprintSha256)
            .isEqualTo(original.certFingerprintSha256)
    }

    @Test
    fun `missing alias throws a clear error`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        SelfSignedCert.loadOrCreate(file, alias = "one")
        val e = assertThrows<IllegalStateException> { SelfSignedCert.loadOrCreate(file, alias = "two") }
        assertThat(e.message).contains("two")
    }

    @Test
    fun `names the requested hosts as subject alternative names`(@TempDir dir: Path) {
        val config = SelfSignedCert.loadOrCreate(
            File(dir.toFile(), "tls.p12"),
            dnsNames = listOf("localhost", "phone.local"),
            ipAddresses = listOf("127.0.0.1"),
        )
        val cert = config.keyStore.getCertificate(config.keyAlias) as X509Certificate
        val names = cert.subjectAlternativeNames.map { it[0] to it[1] }
        assertThat(names).containsExactly(2 to "localhost", 2 to "phone.local", 7 to "127.0.0.1")
    }

    @Test
    fun `keeps a certificate that already names every host, even when asked for fewer`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        val first = SelfSignedCert.loadOrCreate(file, dnsNames = listOf("localhost", "phone.local"))
        assertThat(SelfSignedCert.loadOrCreate(file, dnsNames = listOf("PHONE.local")).certFingerprintSha256)
            .isEqualTo(first.certFingerprintSha256)
        assertThat(SelfSignedCert.loadOrCreate(file).certFingerprintSha256).isEqualTo(first.certFingerprintSha256)
    }

    @Test
    fun `regenerates when a requested host is missing`(@TempDir dir: Path) {
        val file = File(dir.toFile(), "tls.p12")
        val old = SelfSignedCert.loadOrCreate(file)
        val renamed = SelfSignedCert.loadOrCreate(file, dnsNames = listOf("phone.local"), ipAddresses = listOf("127.0.0.1"))
        assertThat(renamed.certFingerprintSha256).isNotEqualTo(old.certFingerprintSha256)
        // And it sticks.
        assertThat(SelfSignedCert.loadOrCreate(file, dnsNames = listOf("phone.local"), ipAddresses = listOf("127.0.0.1")).certFingerprintSha256)
            .isEqualTo(renamed.certFingerprintSha256)
    }

    @Test
    fun `PEM export round-trips to the same certificate`(@TempDir dir: Path) {
        val config = SelfSignedCert.loadOrCreate(File(dir.toFile(), "tls.p12"))
        val pem = config.certificatePem
        assertThat(pem).startsWith("-----BEGIN CERTIFICATE-----\n")
        assertThat(pem).endsWith("-----END CERTIFICATE-----\n")
        val parsed = java.security.cert.CertificateFactory.getInstance("X.509")
            .generateCertificate(pem.byteInputStream()) as X509Certificate
        assertThat(parsed).isEqualTo(config.keyStore.getCertificate(config.keyAlias))
    }

    @Test
    fun `Android's ambiguous mac error counts as corruption, not a wrong password`() {
        assertThat(SelfSignedCert.isDefinitelyWrongPassword(IOException("mac invalid - wrong password or corrupted file"))).isFalse()
        assertThat(SelfSignedCert.isDefinitelyWrongPassword(IOException("x", UnrecoverableKeyException("bad")))).isTrue()
    }
}
