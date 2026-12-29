package io.droidmcp.app.feature.home

import io.droidmcp.app.R
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.permissions.Capability
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.isTailscaleAddress
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.localHost
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.core.ToolCallAudit

/** Which client the connect card shows instructions for. */
enum class ClientKind(val label: String) {
    ClaudeCode("Claude Code"),
    Codex("Codex"),
    VsCode("VS Code"),
    Json("JSON"),
}

/** How the computer reaches the phone. */
enum class Route(val label: String) {
    Wifi("Wi-Fi"),
    Usb("USB"),

    /** Tailscale or another VPN; offered only with VPN access on. */
    Vpn("VPN"),
}

data class HomeState(
    val status: ServerStatus = ServerStatus.Stopped,
    /** Null until the first network reading arrives. */
    val network: LocalNetwork? = null,
    val token: String? = null,
    val port: Int = 8080,
    val tls: Boolean = false,
    /** SHA-256 of the HTTPS certificate clients pin; null while HTTPS is off or not started. */
    val tlsFingerprint: String? = null,
    /** The HTTPS certificate (PEM) for clients that trust it as a file; null like [tlsFingerprint]. */
    val tlsCertificate: String? = null,
    /** Whether computers can reach the phone as `<name>.local`. */
    val localName: LocalNameState = LocalNameState.Off,
    /** The user chose the IP address over the `.local` name. */
    val preferIp: Boolean = false,
    val client: ClientKind = ClientKind.ClaudeCode,
    val route: Route = Route.Wifi,
    /** USB was picked for the user because there was no Wi-Fi address; undone when one appears. */
    val autoUsb: Boolean = false,
    /** The server listens on localhost only, so USB is the only route. */
    val usbOnly: Boolean = false,
    /** Requests on the VPN address are served, so [Route.Vpn] is offered. */
    val vpnEnabled: Boolean = false,
    val tokenVisible: Boolean = false,
    val restartNeeded: Boolean = false,
    /** Trusted Wi-Fi paused while the app was closed; offer "All the time" location. */
    val pausedWhileClosed: Boolean = false,
    /** The server stopped on its own after this many minutes without a tool call; null otherwise. */
    val stoppedWhenIdle: Int? = null,
    val missingEssentials: List<String> = emptyList(),
    /** The user dismissed the nudge about [missingEssentials]. */
    val essentialsHintDismissed: Boolean = false,
    val lastCall: ToolCallAudit? = null,
    val callsToday: Int = 0,
    /** [callsToday] hit the feed limit, so the real number is higher. */
    val callsTodayCapped: Boolean = false,
    /** A newer release the user hasn't dismissed, or null. */
    val updateAvailable: String? = null,
    /** "Try asking" suggestions for what's allowed right now, as string resources read when shown. */
    val examples: List<Int> = emptyList(),
    /** The HTTPS certificate was made again; computers need the new one. */
    val certificateChanged: Boolean = false,
    /** How many things shared from other apps wait for a computer. */
    val sharedCount: Int = 0,
) {
    /** Running and no call has come in since the server started. */
    val waitingForFirstCall: Boolean
        get() {
            val running = status as? ServerStatus.Running ?: return false
            val last = lastCall ?: return true
            return last.timestamp < running.startedAt
        }

    /** Where clients connect, or null until the token and an address are known. */
    val connection: ConnectionInfo?
        get() {
            // While running, show what the live server uses, not settings waiting for a restart.
            val live = status as? ServerStatus.Running
            val t = live?.token ?: token ?: return null
            val p = live?.port ?: port
            val secure = live?.tls ?: tls
            val host = when (route) {
                Route.Usb -> "localhost"
                Route.Wifi -> wifiName?.let(::localHost) ?: network?.address ?: return null
                Route.Vpn -> network?.vpnAddress ?: return null
            }
            return ConnectionInfo(host = host, port = p, tls = secure, token = t)
        }

    /** The text the big copy button copies. */
    val configText: String?
        get() = connection?.let {
            when (client) {
                ClientKind.ClaudeCode -> it.claudeCodeCommand()
                ClientKind.Codex -> it.codexConfig()
                ClientKind.VsCode -> it.vsCodeConfig()
                ClientKind.Json -> it.jsonConfig()
            }
        }

    /**
     * Over HTTPS, one command for [shell] that saves the certificate, adds the phone to Claude Code
     * and starts it; null over HTTP or before the certificate is known.
     */
    fun setupCommand(shell: TrustShell): String? =
        if (certificateMismatch) null else setupCommand(connection, tlsCertificate, shell)

    /** Same text with the token masked, for showing on screen. */
    val configPreview: String?
        get() {
            val text = configText ?: return null
            val t = connection?.token ?: return text
            return if (tokenVisible) text else text.replace(t, mask(t))
        }

    val isRunning: Boolean get() = status is ServerStatus.Running

    /** The `.local` name the Wi-Fi command uses, or null when it uses the IP address. */
    val wifiName: String? get() = (localName as? LocalNameState.Active)?.name
        // Only over HTTPS: see localNameTarget.
        ?.takeIf { (status as? ServerStatus.Running)?.tls == true }
        ?.takeUnless { preferIp }

    /** The phone answers for its name, so the user can choose between the name and the IP. */
    val canUseName: Boolean get() = localName is LocalNameState.Active && route == Route.Wifi

    /**
     * HTTPS over Wi-Fi by IP address: the certificate names `localhost` and the `.local` name, not
     * addresses, so clients that check names (Claude Code) will refuse it.
     */
    val certificateMismatch: Boolean
        get() = connection?.let { it.tls && (route == Route.Wifi && wifiName == null || vpnUncertified) } ?: false

    /** HTTPS over a VPN whose address the certificate doesn't carry: only Tailscale's goes in. */
    val vpnUncertified: Boolean
        get() = route == Route.Vpn && !isTailscaleAddress(network?.vpnAddress)

    /** Routes to offer: only USB with USB only, VPN only while it's served. */
    val routes: List<Route>
        get() = when {
            usbOnly -> listOf(Route.Usb)
            vpnEnabled -> listOf(Route.Wifi, Route.Usb, Route.Vpn)
            else -> listOf(Route.Wifi, Route.Usb)
        }

    /** The VPN route is picked but the phone has no VPN address right now. */
    val vpnMissing: Boolean get() = route == Route.Vpn && network != null && network.vpnAddress == null

    /** The port clients reach: the running server's, else the saved one. */
    val activePort: Int get() = connection?.port ?: (status as? ServerStatus.Running)?.port ?: port

    /** Address is a mobile-data or VPN one: computers on the home Wi-Fi likely can't reach it. */
    val offWifi: Boolean get() = route == Route.Wifi && network?.address != null && network.onWifi.not()

    /** True once the token and the network are known, so "no Wi-Fi" isn't shown while loading. */
    val connectionKnown: Boolean get() = token != null && network != null

    companion object {
        fun mask(token: String): String = "•".repeat(8) + token.takeLast(4)
    }
}

/** Pure: fold a network reading into the state, auto-picking USB without Wi-Fi and undoing it after. */
fun HomeState.withNetwork(n: LocalNetwork): HomeState = when {
    usbOnly -> copy(network = n)
    n.address == null && route == Route.Wifi -> copy(network = n, route = Route.Usb, autoUsb = true)
    n.address != null && autoUsb -> copy(network = n, route = Route.Wifi, autoUsb = false)
    else -> copy(network = n)
}

sealed interface HomeIntent {
    data object ToggleServer : HomeIntent
    data class SelectClient(val client: ClientKind) : HomeIntent
    data class SelectRoute(val route: Route) : HomeIntent
    data object ToggleTokenVisible : HomeIntent
    data object CopyConfig : HomeIntent
    data object CopyUrl : HomeIntent
    data object CopyToken : HomeIntent
    data object CopyFingerprint : HomeIntent
    data object CopyAdbForward : HomeIntent
    data object OpenPermissions : HomeIntent
    data object OpenActivity : HomeIntent
    data object DismissEssentialsHint : HomeIntent
    data object OpenUpdate : HomeIntent
    data object DismissUpdate : HomeIntent
    data class CopyExample(val prompt: String) : HomeIntent
    data object OpenComputers : HomeIntent
    data object AllowBackgroundLocation : HomeIntent
    data object DismissPausedWhileClosed : HomeIntent
    data object DismissStoppedWhenIdle : HomeIntent
    data object ServeOnThisNetwork : HomeIntent
    data class SetPreferIp(val value: Boolean) : HomeIntent
    data object CopyCertificate : HomeIntent
    data object ShareCertificate : HomeIntent
    data class CopyTrustCommand(val shell: TrustShell) : HomeIntent
    data class CopySetupCommand(val shell: TrustShell) : HomeIntent
    data class CopyTokenVariable(val shell: TrustShell) : HomeIntent
    data object OpenShared : HomeIntent
    data object DismissCertificateChanged : HomeIntent
}

/** [ConnectionInfo.claudeCodeSetupPosix] or its PowerShell twin, when [connection] is HTTPS and [pem] is known. */
fun setupCommand(connection: ConnectionInfo?, pem: String?, shell: TrustShell): String? {
    val c = connection?.takeIf { it.tls } ?: return null
    pem ?: return null
    return when (shell) {
        TrustShell.Posix -> c.claudeCodeSetupPosix(pem)
        TrustShell.PowerShell -> c.claudeCodeSetupPowerShell(pem)
    }
}

/** The command that lets file links' `curl` commands find this computer's token, for [shell]. */
fun ConnectionInfo.tokenVariableCommand(shell: TrustShell): String = when (shell) {
    TrustShell.Posix -> tokenVariablePosix()
    TrustShell.PowerShell -> tokenVariablePowerShell()
}

/** Where the user starts Claude Code, for the line that makes it trust the phone's certificate. */
enum class TrustShell(val label: String) {
    Posix("macOS / Linux"),
    PowerShell("Windows"),
}

sealed interface HomeEffect {
    /** Put [text] on the clipboard; [what] names it for the confirmation ("Command copied"). */
    data class Copy(val text: String, val what: String, val sensitive: Boolean) : HomeEffect
    data object NavigatePermissions : HomeEffect
    data object NavigateActivity : HomeEffect
    data object NavigateComputers : HomeEffect
    data object NavigateShared : HomeEffect
    data class OpenUrl(val url: String) : HomeEffect
    data class LaunchGrant(val capability: Capability) : HomeEffect

    /** Offer [pem] as a `.pem` file through the share sheet (email, Quick Share, a chat…). */
    data class ShareCertificate(val pem: String) : HomeEffect
}

/**
 * Pure: up to three example prompts for what the user has allowed, most telling first. Each one
 * shows a capability the user just turned on, so the value is obvious.
 */
fun examplePrompts(granted: Set<String>, limit: Int = 3): List<String> =
    examplePromptIds(granted, limit).map { Strings.get(it) }

/** [examplePrompts] as string resources, so the screen reads them in the current language. */
fun examplePromptIds(granted: Set<String>, limit: Int = 3): List<Int> {
    val byCapability = listOf(
        Capabilities.CALENDAR to R.string.home_example_calendar,
        Capabilities.NOTIFICATION_ACCESS to R.string.home_example_notifications,
        Capabilities.SMS to R.string.home_example_sms,
        Capabilities.USAGE_ACCESS to R.string.home_example_usage,
        // Not a system Settings screen: Android hides overlays there, so guide_user would show nothing.
        Capabilities.OPEN_APPS to R.string.home_example_open_apps,
        Capabilities.SCREEN_CONTROL to R.string.home_example_screen_control,
        Capabilities.CONTACTS to R.string.home_example_contacts,
        Capabilities.PHOTOS to R.string.home_example_photos,
        Capabilities.LOCATION to R.string.home_example_location,
    )
    val always = listOf(
        R.string.home_example_battery,
        R.string.home_example_timer,
    )
    return (byCapability.filter { (id, _) -> id in granted }.map { it.second } + always).take(limit)
}
