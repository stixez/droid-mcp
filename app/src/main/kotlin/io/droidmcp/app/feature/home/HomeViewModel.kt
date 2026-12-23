package io.droidmcp.app.feature.home

import androidx.lifecycle.viewModelScope
import io.droidmcp.app.R
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.app.core.time.startOfDay
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.permissions.PermissionSource
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.ServerControl
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.SettingsStore
import io.droidmcp.app.data.update.UpdateChecker
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.core.ToolCallAudit
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

class HomeViewModel(
    private val server: ServerControl,
    private val settings: SettingsStore,
    private val permissions: PermissionSource,
    network: Flow<LocalNetwork>,
    recentCalls: Flow<List<ToolCallAudit>>,
    private val essentials: List<String>,
    /** The most rows [recentCalls] emits; reaching it means "at least this many". */
    private val recentCallsLimit: Int = Int.MAX_VALUE,
    private val now: () -> Long = System::currentTimeMillis,
    /** This build's version, to tell whether GitHub's latest is newer. */
    private val currentVersion: String = "0",
    private val releasesUrl: String = "",
    localName: Flow<LocalNameState> = flowOf(LocalNameState.Off),
    sharedCount: Flow<Int> = flowOf(0),
) : MviViewModel<HomeState, HomeIntent, HomeEffect>(HomeState()) {

    init {
        viewModelScope.launch {
            // Make sure a token exists before the first command is shown.
            val token = settings.ensureToken()
            setState { copy(token = token) }
        }
        viewModelScope.launch {
            combine(server.status, server.restartNeeded) { status, restart -> status to restart }
                .collect { (status, restart) -> setState { copy(status = status, restartNeeded = restart) } }
        }
        viewModelScope.launch {
            server.tlsFingerprint.collect { setState { copy(tlsFingerprint = it) } }
        }
        viewModelScope.launch {
            server.tlsCertificate.collect { setState { copy(tlsCertificate = it) } }
        }
        viewModelScope.launch {
            localName.collect { setState { copy(localName = it) } }
        }
        viewModelScope.launch {
            sharedCount.collect { setState { copy(sharedCount = it) } }
        }
        viewModelScope.launch {
            server.pausedWhileClosed.collect { setState { copy(pausedWhileClosed = it) } }
        }
        viewModelScope.launch {
            server.stoppedWhenIdle.collect { setState { copy(stoppedWhenIdle = it) } }
        }
        viewModelScope.launch {
            settings.settings.collect { s ->
                val update = s.latestVersion?.takeIf {
                    UpdateChecker.isNewer(it, currentVersion) && it != s.dismissedUpdate
                }
                setState { withSettings(s).copy(updateAvailable = update) }
            }
        }
        viewModelScope.launch {
            network.collect { n -> setState { withNetwork(n) } }
        }
        viewModelScope.launch {
            permissions.granted.collect { granted ->
                setState { copy(missingEssentials = essentials.filterNot { it in granted }, examples = examplePromptIds(granted)) }
            }
        }
        viewModelScope.launch {
            // A broken audit database only costs the activity card, never the app.
            recentCalls.catch { emit(emptyList()) }.collect { calls ->
                val startOfDay = startOfDay(now())
                val today = calls.count { it.timestamp >= startOfDay }
                setState {
                    copy(lastCall = calls.firstOrNull(), callsToday = today, callsTodayCapped = today >= recentCallsLimit)
                }
            }
        }
    }

    override fun onIntent(intent: HomeIntent) {
        when (intent) {
            HomeIntent.ToggleServer -> when (currentState.status) {
                is ServerStatus.Running, is ServerStatus.Paused, ServerStatus.Starting -> server.stop()
                ServerStatus.Stopped, is ServerStatus.Failed -> server.start()
            }
            is HomeIntent.SelectClient -> setState { copy(client = intent.client) }
            is HomeIntent.SelectRoute -> setState { copy(route = intent.route, autoUsb = false) }
            HomeIntent.ToggleTokenVisible -> setState { copy(tokenVisible = !tokenVisible) }
            HomeIntent.CopyConfig -> currentState.configText?.let {
                val what = if (currentState.client == ClientKind.ClaudeCode) R.string.home_copied_command else R.string.home_copied_config
                emit(HomeEffect.Copy(it, Strings.get(what), sensitive = true))
            }
            HomeIntent.CopyUrl -> currentState.connection?.let {
                emit(HomeEffect.Copy(it.url, Strings.get(R.string.home_copied_address), sensitive = false))
            }
            HomeIntent.CopyToken -> currentState.connection?.token?.let {
                emit(HomeEffect.Copy(it, Strings.get(R.string.home_copied_token), sensitive = true))
            }
            HomeIntent.CopyFingerprint -> currentState.tlsFingerprint?.let {
                emit(HomeEffect.Copy(it, Strings.get(R.string.home_copied_fingerprint), sensitive = false))
            }
            HomeIntent.CopyAdbForward -> emit(
                HomeEffect.Copy(
                    ConnectionInfo.adbForwardCommand(currentState.activePort),
                    Strings.get(R.string.home_copied_adb),
                    sensitive = false,
                ),
            )
            HomeIntent.OpenPermissions -> emit(HomeEffect.NavigatePermissions)
            HomeIntent.OpenActivity -> emit(HomeEffect.NavigateActivity)
            HomeIntent.OpenUpdate -> emit(HomeEffect.OpenUrl(releasesUrl))
            HomeIntent.DismissUpdate -> {
                val version = currentState.updateAvailable ?: return
                setState { copy(updateAvailable = null) }
                viewModelScope.launch { settings.update { it.copy(dismissedUpdate = version) } }
            }
            is HomeIntent.CopyExample -> emit(HomeEffect.Copy(intent.prompt, Strings.get(R.string.home_copied_prompt), sensitive = false))
            HomeIntent.OpenComputers -> emit(HomeEffect.NavigateComputers)
            HomeIntent.OpenShared -> emit(HomeEffect.NavigateShared)
            HomeIntent.AllowBackgroundLocation -> {
                server.dismissPausedWhileClosed()
                emit(HomeEffect.LaunchGrant(Capabilities.BACKGROUND_LOCATION))
            }
            HomeIntent.DismissPausedWhileClosed -> server.dismissPausedWhileClosed()
            HomeIntent.DismissStoppedWhenIdle -> server.dismissStoppedWhenIdle()
            HomeIntent.ServeOnThisNetwork -> server.serveOnThisNetwork()
            is HomeIntent.SetPreferIp -> setState { copy(preferIp = intent.value) }
            HomeIntent.CopyCertificate -> currentState.tlsCertificate?.let {
                emit(HomeEffect.Copy(it, Strings.get(R.string.home_copied_certificate), sensitive = false))
            }
            HomeIntent.ShareCertificate -> currentState.tlsCertificate?.let { emit(HomeEffect.ShareCertificate(it)) }
            is HomeIntent.CopyTrustCommand -> emit(
                HomeEffect.Copy(
                    when (intent.shell) {
                        TrustShell.Posix -> ConnectionInfo.trustCommandPosix()
                        TrustShell.PowerShell -> ConnectionInfo.trustCommandPowerShell()
                    },
                    Strings.get(R.string.home_copied_command),
                    sensitive = false,
                ),
            )
            is HomeIntent.CopySetupCommand -> currentState.setupCommand(intent.shell)?.let {
                emit(HomeEffect.Copy(it, Strings.get(R.string.home_copied_command), sensitive = true))
            }
            is HomeIntent.CopyTokenVariable -> currentState.connection?.let {
                emit(HomeEffect.Copy(it.tokenVariableCommand(intent.shell), Strings.get(R.string.home_copied_command), sensitive = true))
            }
            HomeIntent.DismissCertificateChanged -> {
                setState { copy(certificateChanged = false) }
                viewModelScope.launch { settings.update { it.copy(certificateChanged = false) } }
            }
            HomeIntent.DismissEssentialsHint -> {
                setState { copy(essentialsHintDismissed = true) }
                viewModelScope.launch { settings.update { it.copy(essentialsHintDismissed = true) } }
            }
        }
    }

}

/** Pure: fold the saved settings into the screen state. */
internal fun HomeState.withSettings(s: AppSettings): HomeState = copy(
    essentialsHintDismissed = s.essentialsHintDismissed,
    certificateChanged = s.certificateChanged,
    token = s.token ?: token,
    port = s.activePort,
    tls = s.tlsEnabled,
    usbOnly = s.usbOnly,
    vpnEnabled = s.vpnEnabled,
).let { next ->
    when {
        // VPN access turned off while its route was picked.
        !s.vpnEnabled && next.route == Route.Vpn && !s.usbOnly -> next.copy(route = Route.Wifi)
        // USB only can't be reached over Wi-Fi.
        s.usbOnly -> next.copy(route = Route.Usb, autoUsb = false)
        // Leaving it: back to Wi-Fi, or USB for now (picked for the user) until Wi-Fi has an address.
        usbOnly -> next.copy(route = Route.Usb, autoUsb = true).let { st -> st.network?.let(st::withNetwork) ?: st }
        else -> next
    }
}
