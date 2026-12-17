package io.droidmcp.app

import io.droidmcp.app.feature.computers.ComputersState

import io.droidmcp.app.feature.home.TrustShell

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.isTailscaleAddress
import io.droidmcp.app.data.server.learnVpnAddress
import io.droidmcp.app.data.server.servesLocalAddress
import io.droidmcp.app.data.server.VpnLinks
import io.droidmcp.app.data.server.canonicalAddress
import io.droidmcp.app.data.server.localInterfaceName
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.feature.home.HomeState
import io.droidmcp.app.feature.home.Route
import io.droidmcp.app.feature.home.withSettings
import io.droidmcp.app.feature.settings.vpnStatusText
import org.junit.Test

/** Tailscale and other VPNs: which requests are served, what's remembered, what Home offers. */
class RemoteAccessTest {

    @Test fun `Tailscale's range is 100_64 to 100_127`() {
        assertThat(isTailscaleAddress("100.64.0.1")).isTrue()
        assertThat(isTailscaleAddress("100.101.102.103")).isTrue()
        assertThat(isTailscaleAddress("100.127.255.255")).isTrue()
        assertThat(isTailscaleAddress("::ffff:100.100.1.1")).isTrue()
        assertThat(isTailscaleAddress("100.63.255.255")).isFalse()
        assertThat(isTailscaleAddress("100.128.0.1")).isFalse()
        assertThat(isTailscaleAddress("192.168.1.20")).isFalse()
        assertThat(isTailscaleAddress("100.64.0")).isFalse()
        assertThat(isTailscaleAddress("100.64.0.999")).isFalse()
        assertThat(isTailscaleAddress(null)).isFalse()
    }

    @Test fun `with VPN access off, requests that came in over a VPN are refused`() {
        val vpn = VpnLinks(interfaces = setOf("tun0"), addresses = setOf("100.101.102.103", "fd7a:115c:a1e0:0:0:0:0:1234"))
        fun serves(local: String, iface: String?, enabled: Boolean = false, links: VpnLinks = vpn) =
            servesLocalAddress(local, iface, enabled, links)
        assertThat(serves("192.168.1.20", "wlan0")).isTrue()
        assertThat(serves("127.0.0.1", "lo")).isTrue()
        assertThat(serves("100.101.102.103", "tun0")).isFalse()
        // IPv6 on the tailnet, by interface and by address, in any spelling.
        assertThat(serves("fd7a:115c:a1e0::1234", "tun0")).isFalse()
        assertThat(serves("fd7a:115c:a1e0::1234", null)).isFalse()
        assertThat(serves("::ffff:100.101.102.103", null)).isFalse()
        // A VPN the network flow hasn't reported yet still arrives on a tun interface.
        assertThat(serves("10.8.0.2", "tun1", links = VpnLinks())).isFalse()
        // A Wi-Fi handing out carrier-grade NAT addresses (Tailscale's range) is still served.
        assertThat(serves("100.72.3.15", "wlan0", links = VpnLinks())).isTrue()
        assertThat(serves("100.101.102.103", "tun0", enabled = true)).isTrue()
    }

    @Test fun `addresses compare in one spelling, and names are never resolved`() {
        assertThat(canonicalAddress("::FFFF:10.0.0.1")).isEqualTo("10.0.0.1")
        assertThat(canonicalAddress("fe80::1%wlan0")).isEqualTo("fe80:0:0:0:0:0:0:1")
        assertThat(canonicalAddress("FD7A:115C:A1E0::1234")).isEqualTo("fd7a:115c:a1e0:0:0:0:0:1234")
        assertThat(canonicalAddress("phone.example")).isEqualTo("phone.example")
        assertThat(localInterfaceName("fe80::1%wlan0")).isEqualTo("wlan0")
    }

    @Test fun `only a Tailscale address is remembered, and only with VPN access on`() {
        val tailscale = LocalNetwork("192.168.1.20", onWifi = true, vpnAddress = "100.101.102.103")
        assertThat(learnVpnAddress(tailscale, AppSettings())).isNull()
        val on = AppSettings(vpnEnabled = true)
        assertThat(learnVpnAddress(tailscale, on)?.tailscaleAddress).isEqualTo("100.101.102.103")
        assertThat(learnVpnAddress(tailscale, on.copy(tailscaleAddress = "100.101.102.103"))).isNull()
        assertThat(learnVpnAddress(tailscale.copy(vpnAddress = "10.8.0.2"), on)).isNull()
        assertThat(learnVpnAddress(tailscale.copy(vpnAddress = null), on)).isNull()
    }

    @Test fun `the certificate names the Tailscale address only while it's served`() {
        val s = AppSettings(tailscaleAddress = "100.101.102.103")
        assertThat(s.certificateAddresses()).containsExactly("127.0.0.1")
        assertThat(s.copy(vpnEnabled = true).certificateAddresses()).containsExactly("127.0.0.1", "100.101.102.103").inOrder()
    }

    @Test fun `Home offers the VPN route only while it's served, and uses the VPN address`() {
        val net = LocalNetwork("192.168.1.20", onWifi = true, vpnAddress = "100.101.102.103")
        val home = HomeState(network = net, token = "t".repeat(32)).withSettings(AppSettings(vpnEnabled = true))
        assertThat(home.routes).containsExactly(Route.Wifi, Route.Usb, Route.Vpn).inOrder()
        val vpn = home.copy(route = Route.Vpn)
        assertThat(vpn.connection?.url).isEqualTo("http://100.101.102.103:8080/mcp")
        assertThat(vpn.vpnMissing).isFalse()
        assertThat(vpn.copy(network = net.copy(vpnAddress = null)).vpnMissing).isTrue()

        // Turned off while picked: back to Wi-Fi.
        val off = vpn.withSettings(AppSettings(vpnEnabled = false))
        assertThat(off.routes).containsExactly(Route.Wifi, Route.Usb).inOrder()
        assertThat(off.route).isEqualTo(Route.Wifi)
        assertThat(HomeState().withSettings(AppSettings(usbOnly = true, vpnEnabled = true)).routes).containsExactly(Route.Usb)
    }

    @Test fun `over HTTPS, only Tailscale's VPN address is in the certificate`() {
        val net = LocalNetwork("192.168.1.20", onWifi = true, vpnAddress = "10.8.0.2")
        val home = HomeState(network = net, token = "t".repeat(32), tls = true, tlsCertificate = PEM)
            .withSettings(AppSettings(vpnEnabled = true, tlsEnabled = true)).copy(route = Route.Vpn)
        assertThat(home.certificateMismatch).isTrue()
        assertThat(home.setupCommand(TrustShell.Posix)).isNull()
        val tailscale = home.copy(network = net.copy(vpnAddress = "100.101.102.103"))
        assertThat(tailscale.certificateMismatch).isFalse()
        assertThat(tailscale.setupCommand(TrustShell.Posix)).contains("https://100.101.102.103:8443/mcp")
    }

    @Test fun `a computer's sheet offers the one-line setup only for the certified name`() {
        val base = ComputersState(tls = true, certificate = PEM, host = "192.168.1.20")
        assertThat(base.canSetUpInOneLine).isFalse()
        assertThat(base.copy(localName = "droid-mcp").canSetUpInOneLine).isTrue()
        assertThat(base.copy(localName = "droid-mcp", tls = false).canSetUpInOneLine).isFalse()
    }

    @Test fun `the Settings line says which VPN`() {
        assertThat(vpnStatusText("100.101.102.103")).isEqualTo("Tailscale address: 100.101.102.103")
        assertThat(vpnStatusText("10.8.0.2")).isEqualTo("VPN address: 10.8.0.2")
        assertThat(vpnStatusText(null)).startsWith("No VPN is on")
    }
}

private const val PEM = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----"
