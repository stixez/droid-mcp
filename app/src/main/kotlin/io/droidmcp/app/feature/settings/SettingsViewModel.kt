package io.droidmcp.app.feature.settings

import androidx.lifecycle.viewModelScope
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.app.R
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.app.confirm.ApprovalMemory
import io.droidmcp.app.confirm.ApprovalPolicy
import io.droidmcp.app.data.backup.BackupControl
import io.droidmcp.app.data.backup.DocumentIo
import io.droidmcp.app.data.backup.NotABackupException
import io.droidmcp.app.data.backup.SettingsBackup
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.validateLocalName
import io.droidmcp.app.data.server.ServerControl
import io.droidmcp.app.data.settings.AppSettings
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import io.droidmcp.app.data.settings.SettingsStore
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val settings: SettingsStore,
    private val server: ServerControl,
    versionName: String,
    private val approvals: ApprovalMemory? = null,
    network: Flow<LocalNetwork> = emptyFlow(),
    /** Asks GitHub; returns the newer version or null. */
    private val checkForUpdate: suspend () -> String? = { null },
    localName: Flow<LocalNameState> = emptyFlow(),
    private val backups: BackupControl? = null,
    private val documents: DocumentIo? = null,
) : MviViewModel<SettingsState, SettingsIntent, SettingsEffect>(SettingsState(versionName = versionName)) {

    /** Trusted Wi-Fi was turned on while the Wi-Fi name was hidden; trust it once it shows. */
    private var trustFirstNetwork = false

    /** The picked backup file, waiting for its password. */
    private var pendingBackup: ByteArray? = null

    init {
        viewModelScope.launch {
            settings.settings.collect { s ->
                setState {
                    copy(
                        // Keep what the user is typing; only follow the saved port when untouched.
                        portInput = if (portChanged) portInput else s.port.toString(),
                        port = s.port,
                        tls = s.tlsEnabled,
                        strictShellPolicy = s.strictShellPolicy,
                        themeMode = s.themeMode,
                        startOnBoot = s.startOnBoot,
                        checkForUpdates = s.checkForUpdates,
                        usbOnly = s.usbOnly,
                        vpnEnabled = s.vpnEnabled,
                        activeHoursEnabled = s.activeHoursEnabled,
                        activeFrom = s.activeFrom,
                        activeUntil = s.activeUntil,
                        activeDays = s.activeDays,
                        idleStopMinutes = s.idleStopMinutes,
                        trustedWifiOnly = s.trustedWifiOnly,
                        trustedNetworks = s.trustedNetworks.sorted(),
                        unnamedNetworks = s.trustedFingerprints.filterValues { it.isEmpty() }.keys.sorted(),
                        alwaysAllowed = s.alwaysAllowedTools.filter(ApprovalPolicy::canAlwaysAllow).sorted(),
                        computerCount = s.pairedComputers.size,
                        localNameEnabled = s.localNameEnabled,
                        localNameInput = if (localNameChanged) localNameInput else s.localName,
                        localName = s.localName,
                    )
                }
            }
        }
        viewModelScope.launch { server.restartNeeded.collect { setState { copy(restartNeeded = it) } } }
        viewModelScope.launch { server.tlsFingerprint.collect { setState { copy(tlsFingerprint = it) } } }
        viewModelScope.launch { localName.collect { setState { copy(localNameStatus = it) } } }
        viewModelScope.launch {
            network.collect { n ->
                setState { copy(currentSsid = n.ssid, onWifi = n.onWifi, vpnAddress = n.vpnAddress) }
                // Turned on before the Wi-Fi name was readable: once it is, trust this network, the
                // same as turning it on here with the name known.
                val ssid = n.ssid
                if (trustFirstNetwork && ssid != null) {
                    trustFirstNetwork = false
                    update { s -> if (s.trustedWifiOnly && s.trustedNetworks.isEmpty()) s.copy(trustedNetworks = setOf(ssid)) else s }
                }
            }
        }
        approvals?.let { memory ->
            viewModelScope.launch { memory.temporary.collect { setState { copy(temporarilyAllowed = it) } } }
        }
    }

    override fun onIntent(intent: SettingsIntent) {
        when (intent) {
            is SettingsIntent.EditPort -> {
                val digits = intent.text.filter(Char::isDigit).take(5)
                setState { copy(portInput = digits, portError = null) }
            }
            SettingsIntent.SavePort -> {
                val error = validatePort(currentState.portInput)
                if (error != null) {
                    setState { copy(portError = error) }
                    return
                }
                val port = currentState.portInput.toInt()
                viewModelScope.launch {
                    settings.update { it.copy(port = port) }
                    emit(SettingsEffect.Message(Strings.get(R.string.settings_port_set, port)))
                }
            }
            is SettingsIntent.SetTls -> viewModelScope.launch { settings.update { it.copy(tlsEnabled = intent.value) } }
            is SettingsIntent.SetStrictShellPolicy ->
                viewModelScope.launch { settings.update { it.copy(strictShellPolicy = intent.value) } }
            is SettingsIntent.SetThemeMode -> {
                setState { copy(themeMode = intent.mode) }
                viewModelScope.launch { settings.update { it.copy(themeMode = intent.mode) } }
            }
            SettingsIntent.AskRotateToken -> setState { copy(confirmRotate = true) }
            SettingsIntent.CancelRotateToken -> setState { copy(confirmRotate = false) }
            SettingsIntent.ConfirmRotateToken -> {
                setState { copy(confirmRotate = false) }
                viewModelScope.launch {
                    settings.rotateToken()
                    // The old token must stop working now, not at the next manual restart.
                    server.restartIfRunning()
                    emit(SettingsEffect.Message(Strings.get(R.string.settings_rotate_done)))
                }
            }
            SettingsIntent.OpenPermissions -> emit(SettingsEffect.NavigatePermissions)
            SettingsIntent.AllowWifiDetails -> emit(SettingsEffect.LaunchGrant(Capabilities.get(Capabilities.WIFI)))
            SettingsIntent.OpenSource -> emit(SettingsEffect.OpenUrl(SOURCE_URL))
            SettingsIntent.ShowLicenses -> setState { copy(showLicenses = true) }
            SettingsIntent.HideLicenses -> setState { copy(showLicenses = false) }
            is SettingsIntent.SetStartOnBoot -> update { it.copy(startOnBoot = intent.value) }
            is SettingsIntent.SetCheckForUpdates -> update { it.copy(checkForUpdates = intent.value) }
            SettingsIntent.CheckForUpdatesNow -> {
                if (currentState.checkingForUpdates) return
                setState { copy(checkingForUpdates = true) }
                viewModelScope.launch {
                    val newer = checkForUpdate()
                    setState { copy(checkingForUpdates = false) }
                    emit(SettingsEffect.Message(newer?.let { Strings.get(R.string.update_available, it) } ?: Strings.get(R.string.update_latest)))
                }
            }
            is SettingsIntent.SetUsbOnly -> update { it.copy(usbOnly = intent.value) }
            is SettingsIntent.SetVpnEnabled -> update { it.copy(vpnEnabled = intent.value) }
            is SettingsIntent.SetActiveHours -> update { it.copy(activeHoursEnabled = intent.value) }
            is SettingsIntent.EditTime -> setState { copy(editingTime = intent.end) }
            SettingsIntent.CancelTime -> setState { copy(editingTime = null) }
            is SettingsIntent.SetTime -> {
                val end = currentState.editingTime ?: return
                setState { copy(editingTime = null) }
                val minutes = intent.minutes.coerceIn(0, 24 * 60 - 1)
                update { if (end == HoursEnd.From) it.copy(activeFrom = minutes) else it.copy(activeUntil = minutes) }
            }
            is SettingsIntent.ToggleDay -> if (intent.day in 1..7) {
                update { s -> s.copy(activeDays = if (intent.day in s.activeDays) s.activeDays - intent.day else s.activeDays + intent.day) }
            }
            SettingsIntent.AskIdleStop -> setState { copy(choosingIdleStop = true) }
            SettingsIntent.CancelIdleStop -> setState { copy(choosingIdleStop = false) }
            is SettingsIntent.SetIdleStop -> {
                setState { copy(choosingIdleStop = false) }
                if (intent.minutes in IDLE_STOP_CHOICES) update { it.copy(idleStopMinutes = intent.minutes) }
            }
            SettingsIntent.StartExport -> setState { copy(backup = BackupDialog.Export()) }
            is SettingsIntent.EditBackupPassword -> setState {
                copy(
                    backup = when (val b = backup) {
                        is BackupDialog.Export -> b.copy(password = intent.text, error = null)
                        is BackupDialog.Unlock -> b.copy(password = intent.text, error = null)
                        else -> b
                    },
                )
            }
            is SettingsIntent.EditBackupConfirm -> setState {
                copy(backup = (backup as? BackupDialog.Export)?.copy(confirm = intent.text, error = null) ?: backup)
            }
            is SettingsIntent.SetBackupSecrets -> setState {
                copy(backup = (backup as? BackupDialog.Export)?.copy(withSecrets = intent.value) ?: backup)
            }
            SettingsIntent.ConfirmExport -> {
                val dialog = currentState.backup as? BackupDialog.Export ?: return
                val error = validateBackupPassword(dialog.password, dialog.confirm)
                if (error != null) {
                    setState { copy(backup = dialog.copy(error = error)) }
                    return
                }
                emit(SettingsEffect.PickBackupDestination(SettingsBackup.FILE_NAME))
            }
            is SettingsIntent.BackupDestinationChosen -> {
                val dialog = currentState.backup as? BackupDialog.Export ?: return
                val uri = intent.uri ?: return
                val backups = backups ?: return
                val documents = documents ?: return
                setState { copy(backup = dialog.copy(working = true)) }
                viewModelScope.launch {
                    val result = runCatching {
                        documents.write(uri, backups.export(dialog.withSecrets, dialog.password.toCharArray()))
                    }
                    setState { copy(backup = null) }
                    emit(
                        SettingsEffect.Message(
                            Strings.get(if (result.isSuccess) R.string.backup_saved else R.string.backup_save_failed),
                        ),
                    )
                }
            }
            SettingsIntent.StartImport -> emit(SettingsEffect.PickBackupSource)
            is SettingsIntent.BackupSourceChosen -> {
                val uri = intent.uri ?: return
                val documents = documents ?: return
                viewModelScope.launch {
                    val bytes = runCatching { documents.read(uri) }.getOrNull()
                    if (bytes == null) {
                        emit(SettingsEffect.Message(Strings.get(R.string.backup_read_failed)))
                        return@launch
                    }
                    pendingBackup = bytes
                    setState { copy(backup = BackupDialog.Unlock()) }
                }
            }
            SettingsIntent.ConfirmUnlock -> {
                val dialog = currentState.backup as? BackupDialog.Unlock ?: return
                val bytes = pendingBackup ?: return
                val backups = backups ?: return
                setState { copy(backup = dialog.copy(working = true)) }
                viewModelScope.launch {
                    try {
                        val contents = backups.open(bytes, dialog.password.toCharArray())
                        setState {
                            copy(
                                backup = if (contents == null) {
                                    dialog.copy(working = false, error = Strings.get(R.string.backup_wrong_password))
                                } else {
                                    BackupDialog.ConfirmRestore(contents)
                                },
                            )
                        }
                    } catch (e: NotABackupException) {
                        pendingBackup = null
                        setState { copy(backup = null) }
                        emit(SettingsEffect.Message(e.message ?: Strings.get(R.string.backup_not_a_backup)))
                    }
                }
            }
            SettingsIntent.ConfirmRestore -> {
                val dialog = currentState.backup as? BackupDialog.ConfirmRestore ?: return
                val backups = backups ?: return
                setState { copy(backup = dialog.copy(working = true)) }
                viewModelScope.launch {
                    val result = runCatching { backups.restore(dialog.contents) }
                    pendingBackup = null
                    setState { copy(backup = null) }
                    emit(SettingsEffect.Message(Strings.get(if (result.isSuccess) R.string.backup_restored else R.string.backup_restore_failed)))
                }
            }
            SettingsIntent.CancelBackup -> {
                pendingBackup = null
                setState { copy(backup = null) }
            }
            is SettingsIntent.SetLocalNameEnabled -> update { it.copy(localNameEnabled = intent.value) }
            is SettingsIntent.EditLocalName ->
                setState { copy(localNameInput = intent.text.lowercase().filterNot(Char::isWhitespace).take(63), localNameError = null) }
            SettingsIntent.SaveLocalName -> {
                val name = currentState.localNameInput
                val error = validateLocalName(name)
                if (error != null) {
                    setState { copy(localNameError = error) }
                    return
                }
                update { it.copy(localName = name) }
                emit(
                    SettingsEffect.Message(
                        Strings.get(if (currentState.tls) R.string.settings_local_name_saved_tls else R.string.settings_local_name_saved),
                    ),
                )
            }
            is SettingsIntent.SetTrustedWifiOnly -> {
                val ssid = currentState.currentSsid
                update { s ->
                    // Turning it on while on a known Wi-Fi trusts that network, so it doesn't pause at once.
                    val networks = if (intent.value && ssid != null && s.trustedNetworks.isEmpty()) setOf(ssid) else s.trustedNetworks
                    s.copy(trustedWifiOnly = intent.value, trustedNetworks = networks)
                }
                // The feature needs the Wi-Fi name, so ask for access right away rather than
                // sending the user off to find it. If it's granted already, Location is off; the
                // hint under the switch says so.
                trustFirstNetwork = intent.value && ssid == null
                if (intent.value && ssid == null) {
                    emit(SettingsEffect.LaunchGrant(Capabilities.get(Capabilities.WIFI)))
                }
            }
            SettingsIntent.TrustCurrentNetwork -> {
                val ssid = currentState.currentSsid ?: return
                update { it.copy(trustedNetworks = it.trustedNetworks + ssid) }
            }
            is SettingsIntent.ForgetNetwork -> update {
                it.copy(
                    trustedNetworks = it.trustedNetworks - intent.ssid,
                    trustedFingerprints = it.trustedFingerprints.filterValues { name -> name != intent.ssid },
                )
            }
            is SettingsIntent.ForgetUnnamedNetwork ->
                update { it.copy(trustedFingerprints = it.trustedFingerprints - intent.fingerprint) }
            is SettingsIntent.ForgetAlwaysAllowed -> approvals?.forgetAlways(intent.tool)
            SettingsIntent.ForgetTemporaryApprovals -> approvals?.forgetTemporary()
            is SettingsIntent.ForgetTemporaryApproval -> approvals?.forgetTemporary(intent.tool)
            SettingsIntent.CopyFingerprint -> currentState.tlsFingerprint?.let { emit(SettingsEffect.Copy(it, Strings.get(R.string.settings_fingerprint))) }
            SettingsIntent.OpenComputers -> emit(SettingsEffect.NavigateComputers)
        }
    }

    private fun update(transform: (AppSettings) -> AppSettings) {
        viewModelScope.launch { settings.update(transform) }
    }

    companion object {
        const val SOURCE_URL = "https://github.com/stixez/droid-mcp"
    }
}
