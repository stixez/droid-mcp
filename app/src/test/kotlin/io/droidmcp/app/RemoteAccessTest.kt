package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.isTailscaleAddress
import io.droidmcp.app.data.server.learnVpnAddress
import io.droidmcp.app.data.server.servesLocalAddress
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

    @Test fun `with VPN access off, only the VPN's address is refused`() {
        assertThat(servesLocalAddress("192.168.1.20", vpnEnabled = false, vpnAddress = "10.8.0.2")).isTrue()
        assertThat(servesLocalAddress("127.0.0.1", vpnEnabled = false, vpnAddress = null)).isTrue()
        assertThat(servesLocalAddress("10.8.0.2", vpnEnabled = false, vpnAddress = "10.8.0.2")).isFalse()
        assertThat(servesLocalAddress("::ffff:10.8.0.2", vpnEnabled = false, vpnAddress = "10.8.0.2")).isFalse()
        // Tailscale's range even before the network flow has reported the VPN.
        assertThat(servesLocalAddress("100.101.102.103", vpnEnabled = false, vpnAddress = null)).isFalse()
        assertThat(servesLocalAddress("100.101.102.103", vpnEnabled = true, vpnAddress = null)).isTrue()
        assertThat(servesLocalAddress("10.8.0.2", vpnEnabled = true, vpnAddress = "10.8.0.2")).isTrue()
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

    @Test fun `the Settings line says which VPN`() {
        assertThat(vpnStatusText("100.101.102.103")).isEqualTo("Tailscale address: 100.101.102.103")
        assertThat(vpnStatusText("10.8.0.2")).isEqualTo("VPN address: 10.8.0.2")
        assertThat(vpnStatusText(null)).startsWith("No VPN is on")
    }
}
