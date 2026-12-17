package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.feature.home.TrustShell
import io.droidmcp.app.feature.home.setupCommand
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.MdnsCodec
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.data.server.localNameTarget
import io.droidmcp.app.data.server.validateLocalName
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.feature.computers.ComputersState
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.feature.home.HomeState
import io.droidmcp.app.feature.home.Route
import io.droidmcp.app.feature.settings.SettingsState
import io.droidmcp.app.feature.settings.localNameStatusText
import org.junit.Test
import java.io.ByteArrayOutputStream

/** The phone's `.local` name: the mDNS messages, when it answers, and where the name is used. */
class LocalNameTest {

    private val ip = byteArrayOf(192.toByte(), 168.toByte(), 1, 23)

    /** A query as a resolver sends it: id 0, one question, optional QU bit. */
    private fun query(name: String, type: Int, unicast: Boolean = false, id: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        fun u16(v: Int) { out.write(v ushr 8 and 0xff); out.write(v and 0xff) }
        u16(id); u16(0); u16(1); u16(0); u16(0); u16(0)
        name.split('.').forEach { out.write(it.length); out.write(it.toByteArray()) }
        out.write(0)
        u16(type)
        u16(if (unicast) 0x8001 else 1)
        return out.toByteArray()
    }

    @Test fun `reads a question for the name, any case, with the unicast bit`() {
        val message = MdnsCodec.parse(query("Droid-MCP.local", MdnsCodec.TYPE_A, unicast = true))!!
        val asked = MdnsCodec.questionsFor(message, "droid-mcp.local")
        assertThat(asked.single().unicastResponse).isTrue()
        assertThat(MdnsCodec.questionsFor(message, "other.local")).isEmpty()
        // AAAA and ANY are answered too (with the NSEC saying there's no IPv6); other types aren't.
        assertThat(MdnsCodec.questionsFor(MdnsCodec.parse(query("droid-mcp.local", MdnsCodec.TYPE_AAAA))!!, "droid-mcp.local")).hasSize(1)
        assertThat(MdnsCodec.questionsFor(MdnsCodec.parse(query("droid-mcp.local", 16))!!, "droid-mcp.local")).isEmpty()
    }

    @Test fun `the answer carries the address and an NSEC, with cache flush`() {
        val bytes = MdnsCodec.answer("droid-mcp.local", ip)
        val message = MdnsCodec.parse(bytes)!!
        assertThat(message.isResponse).isTrue()
        assertThat(message.questions).isEmpty()
        val a = message.records.first { it.type == MdnsCodec.TYPE_A }
        assertThat(a.name).isEqualTo("droid-mcp.local")
        assertThat(a.data).isEqualTo(ip)
        assertThat(a.ttl).isEqualTo(120L)
        val nsec = message.records.first { it.type == MdnsCodec.TYPE_NSEC }
        assertThat(nsec.name).isEqualTo("droid-mcp.local")
        // Next name, then window 0 / length 1 / bit for type A.
        assertThat(nsec.data.takeLast(3)).containsExactly(0.toByte(), 1.toByte(), 0x40.toByte()).inOrder()
        // Flags: response + authoritative; class has the cache-flush bit.
        assertThat(bytes[2].toInt() and 0xff).isEqualTo(0x84)
        assertThat(classOfFirstAnswer(bytes)).isEqualTo(0x8001)
    }

    @Test fun `a legacy one-shot query gets its id, its question and a short TTL`() {
        val question = MdnsCodec.Question("droid-mcp.local", MdnsCodec.TYPE_A, unicastResponse = false)
        val message = MdnsCodec.parse(MdnsCodec.answer("droid-mcp.local", ip, id = 0x1234, legacyQuestion = question))!!
        assertThat(message.id).isEqualTo(0x1234)
        assertThat(message.questions.single().name).isEqualTo("droid-mcp.local")
        assertThat(message.records.first().ttl).isEqualTo(10L)
    }

    @Test fun `goodbye has TTL 0`() {
        val message = MdnsCodec.parse(MdnsCodec.answer("droid-mcp.local", ip, ttl = 0))!!
        assertThat(message.records.all { it.ttl == 0L }).isTrue()
    }

    @Test fun `another device answering with a different address is a conflict, our own echo isn't`() {
        val other = MdnsCodec.parse(MdnsCodec.answer("droid-mcp.local", byteArrayOf(10, 0, 0, 9)))!!
        assertThat(MdnsCodec.conflictsWith(other, "droid-mcp.local", ip)).isTrue()
        val echo = MdnsCodec.parse(MdnsCodec.answer("droid-mcp.local", ip))!!
        assertThat(MdnsCodec.conflictsWith(echo, "droid-mcp.local", ip)).isFalse()
        // A probe (a query) from someone else checking the same name isn't an answer.
        assertThat(MdnsCodec.conflictsWith(MdnsCodec.parse(MdnsCodec.probe("droid-mcp.local"))!!, "droid-mcp.local", ip)).isFalse()
        val goodbye = MdnsCodec.parse(MdnsCodec.answer("droid-mcp.local", byteArrayOf(10, 0, 0, 9), ttl = 0))!!
        assertThat(MdnsCodec.conflictsWith(goodbye, "droid-mcp.local", ip)).isFalse()
    }

    @Test fun `compressed names are followed, and pointer loops or junk are rejected`() {
        // Header with one answer whose name points back at the question's name (offset 12).
        val q = query("droid-mcp.local", MdnsCodec.TYPE_A)
        val out = ByteArrayOutputStream().apply { write(q) }
        q[2] = 0x84.toByte() // not used further; keep the original header below
        val bytes = out.toByteArray()
        bytes[2] = 0x84.toByte()
        bytes[7] = 1 // one answer
        val answer = byteArrayOf(0xc0.toByte(), 12, 0, 1, 0, 1, 0, 0, 0, 120, 0, 4) + ip
        val message = MdnsCodec.parse(bytes + answer)!!
        assertThat(message.records.single().name).isEqualTo("droid-mcp.local")

        val loop = q.copyOf().also { it[12] = 0xc0.toByte(); it[13] = 12 }
        assertThat(MdnsCodec.parse(loop)).isNull()
        assertThat(MdnsCodec.parse(byteArrayOf(1, 2, 3))).isNull()
        assertThat(MdnsCodec.parse(q, length = q.size - 3)).isNull()
    }

    @Test fun `names`() {
        assertThat(validateLocalName("droid-mcp")).isNull()
        assertThat(validateLocalName("pixel8")).isNull()
        assertThat(validateLocalName("")).isNotNull()
        assertThat(validateLocalName("Pixel")).isNotNull()
        assertThat(validateLocalName("my phone")).isNotNull()
        assertThat(validateLocalName("-x")).isNotNull()
        assertThat(validateLocalName("x".repeat(64))).isNotNull()
    }

    @Test fun `answers only while serving HTTPS on a LAN address, on Android 14+`() {
        val running = ServerStatus.Running(port = 8443, tls = true, token = "t", toolCount = 1, startedAt = 0)
        val wifi = LocalNetwork("192.168.1.23", onWifi = true)
        val s = AppSettings()
        fun target(status: ServerStatus = running, settings: AppSettings = s, net: LocalNetwork = wifi, supported: Boolean = true) =
            localNameTarget(status, settings, net, supported)
        assertThat(target()).isEqualTo("droid-mcp" to "192.168.1.23")
        // Plain HTTP: nothing would prove to a computer that the answer came from this phone.
        assertThat(target(status = running.copy(tls = false, port = 8080))).isNull()
        assertThat(target(supported = false)).isNull()
        assertThat(target(status = ServerStatus.Stopped)).isNull()
        assertThat(target(status = ServerStatus.Paused("x"))).isNull()
        assertThat(target(status = running.copy(usbOnly = true))).isNull()
        assertThat(target(settings = s.copy(localNameEnabled = false))).isNull()
        assertThat(target(net = LocalNetwork("10.0.0.5", onWifi = false))).isNull()
        assertThat(target(settings = s.copy(localName = "Bad Name"))).isNull()
    }

    @Test fun `home uses the name over HTTPS on Wi-Fi unless the user picks the IP`() {
        val running = ServerStatus.Running(port = 8443, tls = true, token = "tok-0123456789abcdef", toolCount = 1, startedAt = 0)
        val base = HomeState(status = running, network = LocalNetwork("192.168.1.23", onWifi = true), token = "tok-0123456789abcdef", tls = true)
        assertThat(base.connection?.host).isEqualTo("192.168.1.23")
        val named = base.copy(localName = LocalNameState.Active("droid-mcp"))
        assertThat(named.connection?.url).isEqualTo("https://droid-mcp.local:8443/mcp")
        assertThat(named.canUseName).isTrue()
        assertThat(named.copy(preferIp = true).connection?.host).isEqualTo("192.168.1.23")
        // A name still being checked isn't used yet.
        assertThat(base.copy(localName = LocalNameState.Checking("droid-mcp")).connection?.host).isEqualTo("192.168.1.23")
        // USB stays on localhost.
        assertThat(named.copy(route = Route.Usb).connection?.host).isEqualTo("localhost")
        assertThat(named.copy(route = Route.Usb).canUseName).isFalse()
        // Never over plain HTTP, even if the responder still says it's answering.
        val plain = named.copy(status = running.copy(tls = false, port = 8080), tls = false)
        assertThat(plain.connection?.url).isEqualTo("http://192.168.1.23:8080/mcp")
    }

    @Test fun `HTTPS by IP is flagged, by name or USB it isn't`() {
        val running = ServerStatus.Running(port = 8443, tls = true, token = "tok-0123456789abcdef", toolCount = 1, startedAt = 0)
        val byIp = HomeState(status = running, network = LocalNetwork("192.168.1.23", onWifi = true), token = "tok-0123456789abcdef", tls = true)
        assertThat(byIp.certificateMismatch).isTrue()
        assertThat(byIp.copy(localName = LocalNameState.Active("droid-mcp")).certificateMismatch).isFalse()
        assertThat(byIp.copy(route = Route.Usb).certificateMismatch).isFalse()
        val plain = byIp.copy(status = running.copy(tls = false, port = 8080), tls = false)
        assertThat(plain.certificateMismatch).isFalse()
    }

    @Test fun `computer commands use the name only over HTTPS`() {
        val state = ComputersState(
            showing = PairedComputer("Laptop", "tok-0123456789abcdef", 1),
            host = "192.168.1.23",
            localName = "droid-mcp",
            tls = true,
            port = 8443,
        )
        assertThat(state.showingConnection?.url).isEqualTo("https://droid-mcp.local:8443/mcp")
        assertThat(state.copy(tls = false, port = 8080).showingConnection?.url).isEqualTo("http://192.168.1.23:8080/mcp")
        assertThat(state.copy(localName = null).showingConnection?.url).isEqualTo("https://192.168.1.23:8443/mcp")
        assertThat(state.copy(localName = null, host = null).showingConnection?.url).isEqualTo("https://PHONE_IP:8443/mcp")
    }

    @Test fun `trust commands and certificate names`() {
        assertThat(ConnectionInfo.trustCommandPosix()).isEqualTo("NODE_EXTRA_CA_CERTS=\"\$HOME/droid-mcp.pem\" claude")
        assertThat(ConnectionInfo.trustCommandPowerShell()).isEqualTo("\$env:NODE_EXTRA_CA_CERTS = \"\$HOME\\droid-mcp.pem\"; claude")
        assertThat(AppSettings().certificateHosts(localNameSupported = true)).containsExactly("localhost", "droid-mcp.local")
        assertThat(AppSettings().certificateHosts(localNameSupported = false)).containsExactly("localhost")
        assertThat(AppSettings(localNameEnabled = false).certificateHosts(localNameSupported = true)).containsExactly("localhost")
    }

    @Test fun `one-line setup saves the certificate, adds the server and starts Claude Code`() {
        val pem = "-----BEGIN CERTIFICATE-----\nMIIBkTCB+wIJ\nAbC/9+=\n-----END CERTIFICATE-----\n"
        val c = ConnectionInfo("droid-mcp.local", 8443, tls = true, token = "tok")
        assertThat(c.claudeCodeSetupPosix(pem)).isEqualTo(
            "printf '%s\\n' '-----BEGIN CERTIFICATE-----' 'MIIBkTCB+wIJ' 'AbC/9+=' '-----END CERTIFICATE-----' > \"\$HOME/droid-mcp.pem\" && " +
                "{ claude mcp remove phone >/dev/null 2>&1; claude mcp add --transport http phone https://droid-mcp.local:8443/mcp --header \"Authorization: Bearer tok\"; }; " +
                "NODE_EXTRA_CA_CERTS=\"\$HOME/droid-mcp.pem\" claude",
        )
        assertThat(c.claudeCodeSetupPowerShell(pem.replace("\n", "\r\n"))).isEqualTo(
            "Set-Content -Path \"\$HOME\\droid-mcp.pem\" -Encoding ascii -Value '-----BEGIN CERTIFICATE-----','MIIBkTCB+wIJ','AbC/9+=','-----END CERTIFICATE-----'; " +
                "claude mcp remove phone *> \$null; claude mcp add --transport http phone https://droid-mcp.local:8443/mcp --header \"Authorization: Bearer tok\"; " +
                "\$env:NODE_EXTRA_CA_CERTS = \"\$HOME\\droid-mcp.pem\"; claude",
        )
        // Anything but plain PEM never reaches a shell.
        assertThat(c.claudeCodeSetupPosix("-----BEGIN CERTIFICATE-----\n'; rm -rf ~; '\n")).isNull()
        assertThat(c.claudeCodeSetupPosix("not a certificate")).isNull()
        // Over HTTP there's no certificate to save.
        assertThat(setupCommand(c.copy(tls = false), pem, TrustShell.Posix)).isNull()
        assertThat(setupCommand(c, null, TrustShell.Posix)).isNull()
        assertThat(setupCommand(c, pem, TrustShell.PowerShell)).startsWith("Set-Content")
    }

    @Test fun `settings status line`() {
        assertThat(localNameStatusText(SettingsState(localNameStatus = LocalNameState.InUse("droid-mcp")))?.second).isTrue()
        assertThat(localNameStatusText(SettingsState(localNameStatus = LocalNameState.Active("droid-mcp")))?.first)
            .isEqualTo("Answering as droid-mcp.local")
        assertThat(localNameStatusText(SettingsState(usbOnly = true))?.first).isEqualTo("Not used while USB only is on")
        assertThat(localNameStatusText(SettingsState(tls = false))?.first).startsWith("Used only with HTTPS")
        assertThat(localNameStatusText(SettingsState(tls = true))?.first).isEqualTo("Starts with the server, on Wi-Fi")
    }

    private fun classOfFirstAnswer(bytes: ByteArray): Int {
        // Header (12) + name + type (2): the class follows.
        var at = 12
        while (bytes[at].toInt() != 0) at += (bytes[at].toInt() and 0xff) + 1
        at += 1 + 2
        return (bytes[at].toInt() and 0xff) shl 8 or (bytes[at + 1].toInt() and 0xff)
    }
}
