package io.droidmcp.app.data.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import java.net.Inet4Address
import java.net.Inet6Address

/** The phone's address on the local network, as clients will reach it. */
data class LocalNetwork(
    /** IPv4 address, or null when the phone has no usable network. */
    val address: String?,
    /** The address belongs to Wi-Fi or Ethernet, i.e. a computer on the same LAN can reach it. */
    val onWifi: Boolean,
    /**
     * The Wi-Fi network's name, or null when not on Wi-Fi or Android hides it (reading it needs
     * location access on Android 10+).
     */
    val ssid: String? = null,
    /** On Ethernet rather than Wi-Fi: [onWifi] is true, but there's never a name. */
    val wired: Boolean = false,
    /**
     * Router address, subnet and DNS domain, e.g. `gw=192.168.1.1;net=192.168.1.0/24;dns=lan`.
     * Android shows these to background apps, unlike the name, so a trusted network can be
     * recognised after a reboot. Weaker than the name: another network can use the same values.
     */
    val fingerprint: String? = null,
    /**
     * The phone's IPv4 address on a VPN, such as Tailscale's `100.x`, or null without one. Served
     * only when the user turns on VPN access ([io.droidmcp.app.data.settings.AppSettings.vpnEnabled]).
     */
    val vpnAddress: String? = null,
    /**
     * Other Wi-Fi and wired networks connected at the same time, including any without an IPv4
     * address. The server listens on every interface, so they are held to the same trust rules
     * ([trustVerdict]). Not shown as an address.
     */
    val others: List<LocalNetwork> = emptyList(),
    /** Android's handle for this connection: a reconnect, even to the same network, gets a new one. */
    val connection: Long? = null,
    /** Every VPN's interfaces and addresses (IPv6 too), for refusing requests that come in over one. */
    val vpn: VpnLinks = VpnLinks(),
) {
    /** Every local network the server can be reached on: this one, unless it's mobile data, and [others]. */
    val lans: List<LocalNetwork> get() = if (onWifi) listOf(this) + others else others

    /**
     * What "serve here" is remembered by when nothing can be saved: these connections and addresses.
     * It changes on any reconnect, so the answer never carries over to another network.
     */
    val hereKey: String?
        get() = lans.mapNotNull { lan -> (listOfNotNull(lan.connection?.toString(), lan.address)).joinToString(" ").ifEmpty { null } }
            .joinToString("; ")
            .ifEmpty { null }
}

/**
 * Finds the address a computer on the same Wi-Fi can reach. The default network isn't enough:
 * with a VPN on, it's the tunnel, whose address nobody on the LAN can reach. The server listens
 * on every interface, so the Wi-Fi (or Ethernet) address is the one to show.
 */
class NetworkAddress(context: Context) {

    private val appContext = context.applicationContext

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)

    /**
     * The last Wi-Fi names read, by the network they belong to. Android hides the name from a
     * background app, and network callbacks fire often (signal strength), so without this a
     * routine callback would turn a known network into an unknown one. A reconnect is a new
     * network, so a name never carries over to a different one.
     */
    @Volatile
    private var known: Map<Long, String> = emptyMap()

    fun current(): LocalNetwork {
        val cm = connectivity ?: return LocalNetwork(null, onWifi = false)
        @Suppress("DEPRECATION") // allNetworks is the only way to see non-default networks without a callback.
        val networks = cm.allNetworks
        val vpnLinks = networks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) cm.getLinkProperties(network) else null
        }
        val vpn = vpnLinks.firstNotNullOfOrNull { ipv4(it) }
        val links = VpnLinks(
            interfaces = vpnLinks.mapNotNullTo(HashSet()) { it.interfaceName },
            addresses = vpnLinks.flatMapTo(HashSet()) { l -> l.linkAddresses.mapNotNull { it.address.hostAddress?.let(::canonicalAddress) } },
        )
        val candidates = networks.mapNotNull { network ->
            val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
            val links = cm.getLinkProperties(network)
            val address = ipv4(links)
            // Without IPv4 there's no address to show, but a Wi-Fi or wired network still reaches the server over IPv6.
            if (address == null && !(caps.isLan() && links.hasIpv6())) return@mapNotNull null
            val wired = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            LocalNetwork(address, onWifi = caps.isLan(), wired = wired, fingerprint = fingerprint(links), connection = network.networkHandle)
        }
        val named = withNames(candidates)
        val best = named.firstOrNull { it.onWifi && it.address != null } ?: named.firstOrNull { it.address != null }
        return (best ?: LocalNetwork(null, onWifi = false)).copy(
            vpnAddress = vpn,
            vpn = links,
            others = named.filter { it.onWifi && it !== best },
        )
    }

    /** [networks] with the Wi-Fi name filled in, read now or remembered for the same connection. */
    private fun withNames(networks: List<LocalNetwork>): List<LocalNetwork> {
        val wifis = networks.filter { it.onWifi && !it.wired }
        // Android names one Wi-Fi. With two connected, only the one at the address it reports is that one.
        val current = wifis.singleOrNull() ?: currentWifiAddress()?.let { ip -> wifis.firstOrNull { it.address == ip } }
        val ssid = currentSsid()
        val names = known.filterKeys { handle -> wifis.any { it.connection == handle } } +
            listOfNotNull(current?.connection?.let { handle -> ssid?.let { handle to it } })
        known = names
        return networks.map { net -> names[net.connection]?.let { net.copy(ssid = it) } ?: net }
    }

    /** The IPv4 address of the Wi-Fi that [currentSsid] names. */
    @Suppress("DEPRECATION")
    private fun currentWifiAddress(): String? = runCatching { wifi?.connectionInfo?.ipAddress }.getOrNull()
        ?.takeIf { it != 0 }
        ?.let { ip -> (0..3).joinToString(".") { ((ip ushr (it * 8)) and 0xff).toString() } }

    /** The connected Wi-Fi's name, without quotes; null when unknown or hidden. */
    @Suppress("DEPRECATION") // connectionInfo is still the simplest way to read the SSID once.
    fun currentSsid(): String? {
        val raw = runCatching { wifi?.connectionInfo?.ssid }.getOrNull() ?: return null
        val name = raw.removeSurrounding("\"")
        return name.takeUnless { it.isBlank() || it == "<unknown ssid>" }
    }

    /**
     * Emits whenever any network or its address changes, and when Location is switched on or off
     * (Android shows the Wi-Fi name only while it is on).
     */
    fun observe(): Flow<LocalNetwork> = callbackFlow {
        val locationMode = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                trySend(current())
            }
        }
        ContextCompat.registerReceiver(
            appContext,
            locationMode,
            IntentFilter(LocationManager.MODE_CHANGED_ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        val cm = connectivity
        if (cm == null) {
            trySend(LocalNetwork(null, onWifi = false))
            awaitClose { appContext.unregisterReceiver(locationMode) }
            return@callbackFlow
        }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(current())
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                trySend(current())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(current())
            }

            override fun onLost(network: Network) {
                trySend(current())
            }
        }
        trySend(current())
        // A plain request matches every non-VPN internet network, Wi-Fi included even when it isn't default.
        cm.registerNetworkCallback(NetworkRequest.Builder().build(), callback)
        // That one never matches a VPN, so VPNs coming and going need their own.
        val vpnCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(current())
            }

            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                trySend(current())
            }

            override fun onLost(network: Network) {
                trySend(current())
            }
        }
        cm.registerNetworkCallback(
            NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build(),
            vpnCallback,
        )
        awaitClose {
            cm.unregisterNetworkCallback(callback)
            cm.unregisterNetworkCallback(vpnCallback)
            appContext.unregisterReceiver(locationMode)
        }
    }.distinctUntilChanged()

    private fun ipv4(links: LinkProperties?): String? = links?.linkAddresses
        ?.map { it.address }
        ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isAnyLocalAddress }
        ?.hostAddress

    /** A routable IPv6 address; every link gets a link-local one before it is really connected. */
    private fun LinkProperties?.hasIpv6(): Boolean =
        this?.linkAddresses.orEmpty().any { it.address is Inet6Address && !it.address.isLoopbackAddress && !it.address.isLinkLocalAddress }

    private fun fingerprint(links: LinkProperties?): String? {
        links ?: return null
        val gateway = links.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }
            ?.gateway?.hostAddress ?: return null
        val link = links.linkAddresses.firstOrNull { it.address is Inet4Address } ?: return null
        return networkFingerprint(gateway, link.address.address, link.prefixLength, links.domains)
    }

    private fun NetworkCapabilities.isLan(): Boolean =
        hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
}

/** Pure: see [LocalNetwork.fingerprint]. [address] is the phone's IPv4 address, 4 bytes. */
internal fun networkFingerprint(gateway: String, address: ByteArray, prefixLength: Int, domains: String?): String {
    val bits = prefixLength.coerceIn(0, 32)
    val mask = if (bits == 0) 0 else -1 shl (32 - bits)
    val ip = address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
    val net = ip and mask
    val subnet = (3 downTo 0).joinToString(".") { ((net ushr (it * 8)) and 0xff).toString() }
    val dns = domains?.trim()?.takeIf { it.isNotEmpty() }?.let { ";dns=$it" }.orEmpty()
    return "gw=$gateway;net=$subnet/$bits$dns"
}
