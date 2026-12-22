package io.droidmcp.app.data.server

import androidx.annotation.StringRes
import io.droidmcp.app.R
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.ui.text.Strings
import java.time.LocalDateTime

/**
 * Why the server isn't listening on this network, and whether the user can say "serve here".
 * [needsAppOpen]: the name is hidden only because the app is in the background, so opening it ends the pause.
 */
data class TrustVerdict(
    val reason: String,
    val canServeHere: Boolean = false,
    val needsAppOpen: Boolean = false,
    /** Paused by the active hours, not the network. */
    val outsideHours: Boolean = false,
)

/** Pure: null while [hours] allow serving at [now], else the pause, saying when it ends. */
fun hoursVerdict(hours: ActiveHours, now: LocalDateTime): TrustVerdict? {
    if (hours.allows(now)) return null
    val back = hours.nextChange(now)
        ?: return TrustVerdict(pausedReason(R.string.server_pause_no_active_days), outsideHours = true)
    return TrustVerdict(pausedReason(R.string.server_pause_outside_hours, formatWhen(back, now)), outsideHours = true)
}

/**
 * Pure: null when the server may listen on [net], else why not.
 *
 * - USB only listens on loopback, which no network reaches, so the network doesn't matter.
 * - "Trusted Wi-Fi only" serves on [AppSettings.trustedNetworks], by name, and nowhere else.
 * - Otherwise, without HTTPS the token travels in plain text, so a network the user hasn't
 *   served on before pauses the server until they say "serve here" ([TrustVerdict.canServeHere]).
 *   A readable name is checked against the trusted list, and only that: other networks can share a
 *   fingerprint. While Android hides the name (in the background after a reboot) or there is none
 *   (Ethernet), the network's fingerprint is checked against [AppSettings.trustedFingerprints]
 *   instead. [servedHere] is the connection the user last said "serve here" on
 *   ([LocalNetwork.hereKey]); it holds until the phone reconnects.
 *   Off Wi-Fi and Ethernet the address belongs to mobile data or the phone's own hotspot, where
 *   nobody else on a shared network can listen.
 * - The server listens on every interface, so with several networks connected ([LocalNetwork.others])
 *   each one has to pass.
 *
 * [saved] gives the network rules, which apply at once; [bound] gives what the server was built
 * with (HTTPS, USB only), which needs a restart to change. [hiddenName] explains a hidden name;
 * [hiddenInBackground] says whether it's hidden only because the app is in the background.
 */
fun trustVerdict(
    net: LocalNetwork,
    saved: AppSettings,
    bound: AppSettings,
    servedHere: String?,
    hiddenInBackground: () -> Boolean = { false },
    hiddenName: () -> String,
): TrustVerdict? {
    if (bound.usbOnly) return null
    if (saved.trustedWifiOnly) {
        if (!net.onWifi) return TrustVerdict(pausedReason(R.string.server_pause_not_on_wifi))
        return net.lans.firstNotNullOfOrNull { lan ->
            val ssid = lan.ssid
            when {
                lan.wired -> TrustVerdict(pausedReason(R.string.server_pause_wired_not_trusted))
                ssid != null -> if (ssid in saved.trustedNetworks) null else TrustVerdict(pausedReason(R.string.server_pause_untrusted_wifi, ssid))
                lan === net || net.lans.size == 1 -> TrustVerdict(hiddenName(), needsAppOpen = hiddenInBackground())
                else -> TrustVerdict(pausedReason(R.string.server_pause_second_wifi))
            }
        }
    }
    if (bound.tlsEnabled) return null
    if (servedHere != null && net.hereKey == servedHere) return null
    return net.lans.firstNotNullOfOrNull { lan ->
        val ssid = lan.ssid
        when {
            ssid != null -> if (ssid in saved.trustedNetworks) null else TrustVerdict(unencryptedReason(ssid), canServeHere = true)
            lan.fingerprint != null && lan.fingerprint in saved.trustedFingerprints -> null
            lan.wired -> TrustVerdict(WIRED_REASON, canServeHere = true)
            lan === net || net.lans.size == 1 -> TrustVerdict(hiddenName(), canServeHere = true, needsAppOpen = hiddenInBackground())
            else -> TrustVerdict(pausedReason(R.string.server_pause_second_wifi), canServeHere = true)
        }
    }
}

/**
 * Pure: what to save so the current network stays recognised, or null when nothing changes.
 * A trusted name gets its fingerprint recorded (or moved, when the router changed). A network
 * approved while its name was hidden gets its name trusted once the name shows, but only during
 * the same connection ([servedHere]): later, another network with the same fingerprint could be
 * the one with a name, so the user is asked again.
 */
fun learnTrust(net: LocalNetwork, s: AppSettings, servedHere: String?): AppSettings? {
    if (s.trustedWifiOnly) return null
    val approvedHere = servedHere != null && net.hereKey == servedHere
    val learned = net.lans.fold(s) { acc, lan ->
        val ssid = lan.ssid
        if (ssid == null || (ssid !in acc.trustedNetworks && !approvedHere)) acc else acc.trusting(lan)
    }
    return learned.takeIf { it != s }
}

/** [lan] added to the trusted networks: its name when known, and its fingerprint when it has one. */
private fun AppSettings.trusting(lan: LocalNetwork): AppSettings = copy(
    trustedNetworks = lan.ssid?.let { trustedNetworks + it } ?: trustedNetworks,
    trustedFingerprints = lan.fingerprint?.let { trustedFingerprints + (it to lan.ssid.orEmpty()) } ?: trustedFingerprints,
)

/**
 * "Serve on this network": the settings that trust every network [net] stands for from now on, or
 * null if there is nothing to save. One with neither name nor fingerprint is trusted only for this
 * connection ([LocalNetwork.hereKey]).
 */
fun trustNetwork(net: LocalNetwork, s: AppSettings): AppSettings? {
    val saveable = net.lans.filter { it.ssid != null || it.fingerprint != null }
    if (saveable.isEmpty()) return null
    return saveable.fold(s) { acc, lan -> acc.trusting(lan) }
}

/** Shown on Home with a "Serve on this network" button. */
fun unencryptedReason(ssid: String): String = pausedReason(R.string.server_pause_new_unencrypted, ssid)

val WIRED_REASON: String get() = pausedReason(R.string.server_pause_wired_new)

/** "Paused: " followed by [detail]; [ServerStatus.Paused.detail] takes the prefix off again. */
internal fun pausedReason(@StringRes detail: Int, vararg args: Any): String =
    Strings.get(R.string.server_paused_reason, Strings.get(detail, *args))
