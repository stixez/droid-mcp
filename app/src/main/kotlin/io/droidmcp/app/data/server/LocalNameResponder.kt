package io.droidmcp.app.data.server

import io.droidmcp.app.data.settings.AppSettings
import android.os.Build
import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/** Whether computers can reach the phone as `<name>.local` right now. */
sealed interface LocalNameState {
    data object Off : LocalNameState

    /** Checking that no other device on the network uses the name. */
    data class Checking(val name: String) : LocalNameState

    /** Answering for [name] with the phone's address. */
    data class Active(val name: String) : LocalNameState

    /** Another device answered for [name]; pick another in Settings. */
    data class InUse(val name: String) : LocalNameState

    data class Failed(val name: String, val reason: String) : LocalNameState
}

/**
 * Makes the phone reachable as `<name>.local` on its Wi-Fi by answering multicast DNS questions
 * for that name with its IPv4 address. Macs, Linux with Avahi and Windows 10+ ask this way for
 * any `.local` name, so a client set up once keeps working when the router hands the phone a new
 * address. Android's own mDNS can't publish a host name of the app's choosing, hence this.
 *
 * [run] probes first (RFC 6762 §8: three questions 250 ms apart; any answer means the name is
 * taken), announces, then answers until cancelled, when it says goodbye (TTL 0). Holds a Wi-Fi
 * multicast lock while it runs, since many phones drop multicast otherwise.
 */
class LocalNameResponder(context: Context) {

    private val wifi = context.applicationContext.getSystemService(WifiManager::class.java)

    private val _state = MutableStateFlow<LocalNameState>(LocalNameState.Off)
    val state: StateFlow<LocalNameState> = _state.asStateFlow()

    /** Nothing to answer for (server off, USB only, no Wi-Fi, or the name is switched off). */
    fun idle() {
        _state.value = LocalNameState.Off
    }

    /** Answer for `<name>.local` with [address] until cancelled. */
    suspend fun run(name: String, address: String) = withContext(Dispatchers.IO) {
        val host = localHost(name)
        val ipv4 = runCatching { (InetAddress.getByName(address) as? Inet4Address)?.address }.getOrNull()
        if (ipv4 == null) {
            _state.value = LocalNameState.Failed(name, Strings.get(R.string.localname_no_ipv4))
            return@withContext
        }
        val lock = wifi?.createMulticastLock(LOCK_TAG)?.apply { setReferenceCounted(false) }
        var socket: MulticastSocket? = null
        try {
            lock?.acquire()
            val iface = NetworkInterface.getByInetAddress(InetAddress.getByAddress(ipv4))
            socket = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(MDNS_PORT))
                if (iface != null) networkInterface = iface
                timeToLive = 255
                soTimeout = RECEIVE_TIMEOUT_MS
                joinGroup(InetSocketAddress(GROUP, MDNS_PORT), iface)
            }
            _state.value = LocalNameState.Checking(name)
            if (taken(socket, host, ipv4)) {
                _state.value = LocalNameState.InUse(name)
                return@withContext
            }
            announce(socket, host, ipv4)
            _state.value = LocalNameState.Active(name)
            answerUntilCancelled(socket, host, ipv4)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't answer for $host", e)
            _state.value = LocalNameState.Failed(name, e.message ?: e::class.java.simpleName)
        } finally {
            socket?.let { s ->
                // Tell caches to forget the name now rather than in two minutes.
                if (_state.value is LocalNameState.Active) runCatching { send(s, MdnsCodec.answer(host, ipv4, ttl = 0)) }
                runCatching { s.close() }
            }
            runCatching { if (lock?.isHeld == true) lock.release() }
            if (_state.value !is LocalNameState.InUse && _state.value !is LocalNameState.Failed) {
                _state.value = LocalNameState.Off
            }
        }
    }

    /** Ask three times; true if anyone else answers for [host]. */
    private suspend fun taken(socket: MulticastSocket, host: String, ipv4: ByteArray): Boolean {
        val buffer = ByteArray(MAX_PACKET)
        repeat(PROBES) {
            send(socket, MdnsCodec.probe(host))
            val until = System.currentTimeMillis() + PROBE_INTERVAL_MS
            while (System.currentTimeMillis() < until) {
                val message = receive(socket, buffer) ?: continue
                if (MdnsCodec.conflictsWith(message.first, host, ipv4)) return true
            }
        }
        return false
    }

    private suspend fun announce(socket: MulticastSocket, host: String, ipv4: ByteArray) {
        send(socket, MdnsCodec.answer(host, ipv4))
        delay(ANNOUNCE_GAP_MS)
        send(socket, MdnsCodec.answer(host, ipv4))
    }

    private suspend fun answerUntilCancelled(socket: MulticastSocket, host: String, ipv4: ByteArray) = coroutineScope {
        // receive() times out every RECEIVE_TIMEOUT_MS, so cancellation is seen that often.
        val buffer = ByteArray(MAX_PACKET)
        while (isActive) {
            val (message, from) = receive(socket, buffer) ?: continue
            val asked = MdnsCodec.questionsFor(message, host)
            if (asked.isEmpty()) continue
            if (from.port != MDNS_PORT) {
                // A one-shot resolver (e.g. `dig -p 5353`): answer it directly, echoing its question.
                send(socket, MdnsCodec.answer(host, ipv4, id = message.id, legacyQuestion = asked.first()), from)
            } else {
                send(socket, MdnsCodec.answer(host, ipv4))
            }
        }
    }

    /** One message and its sender, or null after [RECEIVE_TIMEOUT_MS] of silence or an unreadable packet. */
    private fun receive(socket: MulticastSocket, buffer: ByteArray): Pair<MdnsCodec.Message, InetSocketAddress>? {
        val packet = DatagramPacket(buffer, buffer.size)
        try {
            socket.receive(packet)
        } catch (_: SocketTimeoutException) {
            return null
        }
        val message = MdnsCodec.parse(packet.data, packet.length) ?: return null
        return message to InetSocketAddress(packet.address, packet.port)
    }

    private fun send(socket: MulticastSocket, bytes: ByteArray, to: InetSocketAddress = InetSocketAddress(GROUP, MDNS_PORT)) {
        socket.send(DatagramPacket(bytes, bytes.size, to))
    }

    private companion object {
        const val TAG = "LocalNameResponder"
        const val LOCK_TAG = "droid-mcp-local-name"
        const val MDNS_PORT = 5353
        val GROUP: InetAddress = InetAddress.getByName("224.0.0.251")
        const val MAX_PACKET = 9000
        const val RECEIVE_TIMEOUT_MS = 250
        const val PROBES = 3
        const val PROBE_INTERVAL_MS = 250L
        const val ANNOUNCE_GAP_MS = 1_000L
    }
}

/**
 * Pure: the name and address to answer for, or null when computers can't reach the server over
 * the LAN anyway: stopped or paused, listening on USB only, no Wi-Fi or Ethernet address, or the
 * user switched the name off.
 */
/**
 * Before Android 14 the system's mDNS daemon binds port 5353 with SO_REUSEPORT only, which Linux
 * won't share with another app's socket: one of the two would fail, and it could be the system's
 * service discovery. From Android 14 the system stack shares the port (SO_REUSEADDR).
 */
val localNameSupported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

fun localNameTarget(
    status: ServerStatus,
    settings: AppSettings,
    net: LocalNetwork,
    supported: Boolean = localNameSupported,
): Pair<String, String>? {
    if (!supported) return null
    val running = status as? ServerStatus.Running ?: return null
    // HTTPS only. Nothing authenticates an mDNS answer, so over plain HTTP a computer could send
    // its token to whichever device claims the name (on this network or one it joins later). With
    // HTTPS, a client that trusts the certificate refuses any device but this phone.
    if (!running.tls || running.usbOnly || !settings.localNameEnabled || validateLocalName(settings.localName) != null) return null
    val address = net.address?.takeIf { net.onWifi } ?: return null
    return settings.localName to address
}
