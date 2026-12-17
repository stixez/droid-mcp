package io.droidmcp.app.data.server

import io.droidmcp.app.data.settings.AppSettings
import java.net.InetAddress
import java.net.NetworkInterface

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

/** The phone's VPNs as the network flow last saw them: interface names (`tun0`) and every address on them, IPv4 and IPv6. */
data class VpnLinks(val interfaces: Set<String> = emptySet(), val addresses: Set<String> = emptySet())

/**
 * Pure: whether a request that arrived on the phone's [local] address, through [interfaceName]
 * (null when unknown), is served. With [vpnEnabled] off, a request that came in over a VPN is
 * refused, so a tailnet can't reach the phone until the user says so: on a VPN's interface, on any
 * `tun` interface (Android VPNs always use one, so this holds even before [vpn] has caught up), or
 * on any VPN address, IPv6 included. Everything else is served, loopback for USB and a Wi-Fi that
 * hands out addresses in Tailscale's range included.
 */
fun servesLocalAddress(local: String, interfaceName: String?, vpnEnabled: Boolean, vpn: VpnLinks): Boolean {
    if (vpnEnabled) return true
    if (interfaceName != null && (interfaceName in vpn.interfaces || interfaceName.startsWith(TUN))) return false
    return canonicalAddress(local) !in vpn.addresses
}

/**
 * An address literal in one spelling, to compare with [VpnLinks.addresses]: without the IPv4-mapped
 * prefix or a `%scope`, IPv6 as Java prints it. Never resolves a name: only literals are parsed.
 */
fun canonicalAddress(text: String): String {
    val bare = text.substringBefore('%').let { if (it.startsWith(IPV4_MAPPED, ignoreCase = true)) it.substring(IPV4_MAPPED.length) else it }
    val literal = bare.isNotEmpty() && (':' in bare || bare.all { it.isDigit() || it == '.' })
    if (!literal) return bare
    return runCatching { InetAddress.getByName(bare).hostAddress?.substringBefore('%') }.getOrNull() ?: bare
}

/** The phone interface that owns the local address [local] (from a `%scope`, or by lookup); null when unknown. */
fun localInterfaceName(local: String): String? {
    local.substringAfter('%', "").takeIf { it.isNotEmpty() && !it.all(Char::isDigit) }?.let { return it }
    val address = canonicalAddress(local)
    return runCatching { NetworkInterface.getByInetAddress(InetAddress.getByName(address))?.name }.getOrNull()
}

private const val TUN = "tun"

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
