package io.droidmcp.app.data.server

import io.droidmcp.app.data.settings.AppSettings

/**
 * Pure: whether [address] is in 100.64.0.0/10, where Tailscale gives each device a stable address.
 * Carriers use the same range for mobile data behind NAT, so it alone doesn't prove Tailscale.
 */
fun isTailscaleAddress(address: String?): Boolean {
    val parts = address?.removePrefix(IPV4_MAPPED)?.split('.') ?: return false
    if (parts.size != 4) return false
    val octets = parts.map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: return false }
    return octets[0] == 100 && octets[1] in 64..127
}

/**
 * Pure: whether a request that arrived on the phone's own [local] address is served. With
 * [vpnEnabled] off, requests on the VPN's address ([vpnAddress]) or in Tailscale's range are
 * refused, so a tailnet can't reach the phone until the user says so. Everything else (Wi-Fi,
 * loopback for USB) is served as before.
 */
fun servesLocalAddress(local: String, vpnEnabled: Boolean, vpnAddress: String?): Boolean {
    if (vpnEnabled) return true
    val address = local.removePrefix(IPV4_MAPPED)
    return address != vpnAddress && !isTailscaleAddress(address)
}

/**
 * Pure: the settings that remember the phone's Tailscale address, for the HTTPS certificate, or
 * null when nothing changes. Only Tailscale's stable addresses are kept: other VPNs hand out a new
 * one per connection, and each change would mean a new certificate.
 */
fun learnVpnAddress(net: LocalNetwork, s: AppSettings): AppSettings? {
    val address = net.vpnAddress ?: return null
    if (!s.vpnEnabled || !isTailscaleAddress(address) || address == s.tailscaleAddress) return null
    return s.copy(tailscaleAddress = address)
}

private const val IPV4_MAPPED = "::ffff:"
