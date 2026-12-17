package io.droidmcp.app.feature.settings

import io.droidmcp.app.data.permissions.Capability
import io.droidmcp.app.R
import io.droidmcp.app.data.backup.BackupContents
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.app.data.backup.BackupCrypto
import io.droidmcp.app.data.server.ActiveHours
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.settings.ThemeMode

data class SettingsState(
    val port: Int = 8080,
    val portInput: String = "8080",
    val portError: String? = null,
    val tls: Boolean = false,
    val tlsFingerprint: String? = null,
    val strictShellPolicy: Boolean = true,
    val themeMode: ThemeMode = ThemeMode.System,
    val restartNeeded: Boolean = false,
    val versionName: String = "",
    val confirmRotate: Boolean = false,
    val showLicenses: Boolean = false,
    val startOnBoot: Boolean = false,
    val checkForUpdates: Boolean = true,
    val checkingForUpdates: Boolean = false,
    val usbOnly: Boolean = false,
    /** Also answer on Tailscale and other VPNs. */
    val vpnEnabled: Boolean = false,
    /** The phone's VPN address right now, or null without a VPN. */
    val vpnAddress: String? = null,
    val trustedWifiOnly: Boolean = false,
    val trustedNetworks: List<String> = emptyList(),
    /** Fingerprints of networks trusted without a name (hidden at the time, or wired). */
    val unnamedNetworks: List<String> = emptyList(),
    /** Name of the Wi-Fi the phone is on, or null when unknown (needs Wi-Fi details access and Location on). */
    val currentSsid: String? = null,
    val onWifi: Boolean = false,
    val alwaysAllowed: List<String> = emptyList(),
    /** Tools allowed "for 1 hour" right now. */
    val temporarilyAllowed: Map<String, Long> = emptyMap(),
    val computerCount: Int = 0,
    val localNameEnabled: Boolean = true,
    val localName: String = "droid-mcp",
    val localNameInput: String = "droid-mcp",
    val localNameError: String? = null,
    /** What the responder is doing with the saved name right now. */
    val localNameStatus: LocalNameState = LocalNameState.Off,
    val backup: BackupDialog? = null,
    val activeHoursEnabled: Boolean = false,
    val activeFrom: Int = ActiveHours.DEFAULT_START,
    val activeUntil: Int = ActiveHours.DEFAULT_END,
    val activeDays: Set<Int> = ActiveHours.WEEKDAYS,
    /** Which end of the active hours the time picker is open for; null when closed. */
    val editingTime: HoursEnd? = null,
    /** 0 for never. */
    val idleStopMinutes: Int = 0,
    val choosingIdleStop: Boolean = false,
) {
    val localNameChanged: Boolean get() = localNameInput != localName

    val currentNetworkTrusted: Boolean get() = currentSsid != null && currentSsid in trustedNetworks

    /** The trusted list matters: it's the only place served, or, without HTTPS, where it serves without asking. */
    val showNetworks: Boolean
        get() = trustedWifiOnly || (!tls && !usbOnly) || trustedNetworks.isNotEmpty() || unnamedNetworks.isNotEmpty()

    val portChanged: Boolean get() = portInput != port.toString()
}

sealed interface SettingsIntent {
    data class EditPort(val text: String) : SettingsIntent
    data object SavePort : SettingsIntent
    data class SetTls(val value: Boolean) : SettingsIntent
    data class SetStrictShellPolicy(val value: Boolean) : SettingsIntent
    data class SetThemeMode(val mode: ThemeMode) : SettingsIntent
    data object AskRotateToken : SettingsIntent
    data object CancelRotateToken : SettingsIntent
    data object ConfirmRotateToken : SettingsIntent
    data object OpenPermissions : SettingsIntent
    data object AllowWifiDetails : SettingsIntent
    data object OpenSource : SettingsIntent
    data object ShowLicenses : SettingsIntent
    data object HideLicenses : SettingsIntent
    data class SetStartOnBoot(val value: Boolean) : SettingsIntent
    data class SetCheckForUpdates(val value: Boolean) : SettingsIntent
    data object CheckForUpdatesNow : SettingsIntent
    data class SetUsbOnly(val value: Boolean) : SettingsIntent
    data class SetVpnEnabled(val value: Boolean) : SettingsIntent
    data class SetActiveHours(val value: Boolean) : SettingsIntent
    data class EditTime(val end: HoursEnd) : SettingsIntent
    /** [minutes] after midnight for the end being edited. */
    data class SetTime(val minutes: Int) : SettingsIntent
    data object CancelTime : SettingsIntent
    /** 1 = Monday … 7 = Sunday. */
    data class ToggleDay(val day: Int) : SettingsIntent
    data object AskIdleStop : SettingsIntent
    data class SetIdleStop(val minutes: Int) : SettingsIntent
    data object CancelIdleStop : SettingsIntent
    data class SetTrustedWifiOnly(val value: Boolean) : SettingsIntent
    data object TrustCurrentNetwork : SettingsIntent
    data class ForgetNetwork(val ssid: String) : SettingsIntent
    data class ForgetUnnamedNetwork(val fingerprint: String) : SettingsIntent
    data class ForgetAlwaysAllowed(val tool: String) : SettingsIntent
    data object ForgetTemporaryApprovals : SettingsIntent
    data class ForgetTemporaryApproval(val tool: String) : SettingsIntent
    data object CopyFingerprint : SettingsIntent
    data object OpenComputers : SettingsIntent
    data class SetLocalNameEnabled(val value: Boolean) : SettingsIntent
    data class EditLocalName(val text: String) : SettingsIntent
    data object SaveLocalName : SettingsIntent

    data object StartExport : SettingsIntent
    data class EditBackupPassword(val text: String) : SettingsIntent
    data class EditBackupConfirm(val text: String) : SettingsIntent
    data class SetBackupSecrets(val value: Boolean) : SettingsIntent
    data object ConfirmExport : SettingsIntent
    /** The file picked for a new backup; null when the user backed out. */
    data class BackupDestinationChosen(val uri: String?) : SettingsIntent
    data object StartImport : SettingsIntent
    /** The backup file picked to restore; null when the user backed out. */
    data class BackupSourceChosen(val uri: String?) : SettingsIntent
    data object ConfirmUnlock : SettingsIntent
    data object ConfirmRestore : SettingsIntent
    data object CancelBackup : SettingsIntent
}

/** The start or the end of the active hours. */
enum class HoursEnd { From, Until }

/** Choices for "Stop when unused", in minutes; 0 is never. */
val IDLE_STOP_CHOICES = listOf(0, 15, 30, 60, 120, 240)

/** The backup dialogs, one at a time. */
sealed interface BackupDialog {
    val working: Boolean get() = false

    data class Export(
        val password: String = "",
        val confirm: String = "",
        val withSecrets: Boolean = false,
        val error: String? = null,
        override val working: Boolean = false,
    ) : BackupDialog

    data class Unlock(
        val password: String = "",
        val error: String? = null,
        override val working: Boolean = false,
    ) : BackupDialog

    data class ConfirmRestore(val contents: BackupContents, override val working: Boolean = false) : BackupDialog
}

/** Pure: null when [password] and [confirm] can protect a backup, else what's wrong. */
fun validateBackupPassword(password: String, confirm: String): String? = when {
    password.length < BackupCrypto.MIN_PASSWORD -> Strings.get(R.string.backup_password_too_short, BackupCrypto.MIN_PASSWORD)
    password != confirm -> Strings.get(R.string.backup_password_mismatch)
    else -> null
}

/** Pure: what restoring [contents] will do, for the confirmation dialog. */
fun describeRestore(contents: BackupContents): String = buildList {
    add(Strings.get(R.string.backup_restore_replaces))
    val count = contents.computerCount
    if (count > 0) {
        val id = if (contents.hasSecrets) R.plurals.backup_restore_computers_with_tokens else R.plurals.backup_restore_computers_new_tokens
        add(Strings.plural(id, count, count))
    }
    if (contents.hasSecrets && contents.tlsKeystore != null) add(Strings.get(R.string.backup_restore_certificate))
}.joinToString(" ")

sealed interface SettingsEffect {
    data object NavigatePermissions : SettingsEffect
    data object NavigateComputers : SettingsEffect
    data class LaunchGrant(val capability: Capability) : SettingsEffect
    data class OpenUrl(val url: String) : SettingsEffect
    data class Message(val text: String) : SettingsEffect
    data class Copy(val text: String, val what: String) : SettingsEffect

    /** Ask the user where to save a backup, suggesting [fileName]. */
    data class PickBackupDestination(val fileName: String) : SettingsEffect

    /** Ask the user for a backup file to restore. */
    data object PickBackupSource : SettingsEffect
}

/** Pure: null when [text] is a usable port, else what's wrong with it. */
fun validatePort(text: String): String? {
    val port = text.toIntOrNull() ?: return Strings.get(R.string.settings_port_enter_number)
    return when {
        port < 1024 -> Strings.get(R.string.settings_port_too_low)
        port > 65535 -> Strings.get(R.string.settings_port_too_high)
        port == 8443 -> Strings.get(R.string.settings_port_https)
        else -> null
    }
}

/** Pure: `gw=192.168.1.1;net=192.168.1.0/24;dns=lan` -> `192.168.1.0/24 via 192.168.1.1`. */
fun describeFingerprint(fingerprint: String): String {
    val parts = fingerprint.split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }
    val net = parts["net"] ?: return fingerprint
    return listOfNotNull(net, parts["gw"]?.let { Strings.get(R.string.settings_network_via, it) }, parts["dns"]).joinToString(" ")
}
