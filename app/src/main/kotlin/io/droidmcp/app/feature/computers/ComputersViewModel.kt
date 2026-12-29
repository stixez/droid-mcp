package io.droidmcp.app.feature.computers

import io.droidmcp.app.feature.home.tokenVariableCommand
import androidx.lifecycle.viewModelScope
import io.droidmcp.app.R
import io.droidmcp.app.core.mvi.MviViewModel
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.PairingControl
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.SettingsStore
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.core.BrowserPairing
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import io.droidmcp.app.feature.home.setupCommand

class ComputersViewModel(
    private val pairing: PairingControl,
    private val settings: SettingsStore,
    network: Flow<LocalNetwork>,
    /** Client label to the time of its latest call, over the whole activity log. */
    lastUsed: Flow<Map<String?, Long>>,
    status: Flow<ServerStatus> = flowOf(ServerStatus.Stopped),
    /** The tools offered on the phone right now, for "Choose tools". */
    private val toolChoices: suspend () -> List<ToolChoiceGroup> = { emptyList() },
    localName: Flow<LocalNameState> = flowOf(LocalNameState.Off),
    /** The phone's HTTPS certificate (PEM) while it has one. */
    certificate: Flow<String?> = flowOf(null),
) : MviViewModel<ComputersState, ComputersIntent, ComputersEffect>(ComputersState()) {

    /** Ends "Connect through its browser" when its time is up. */
    private var waitTimeout: Job? = null

    init {
        viewModelScope.launch {
            // A broken audit database only costs the "last used" line.
            val lastUse = lastUsed.catch { emit(emptyMap()) }
            combine(settings.settings, lastUse, status) { s, used, st -> Triple(s, used, st) }.collect { (s, lastUse, st) ->
                // A running server keeps its port and scheme until restarted, whatever Settings says now.
                val live = st as? ServerStatus.Running
                setState {
                    copy(
                        computers = s.pairedComputers.map {
                            ComputerUi(it.name, it.createdAt, lastUse[it.name], it.access, it.allowedTools.size, it.approvals, it.allowedTools)
                        },
                        port = live?.port ?: s.activePort,
                        tls = live?.tls ?: s.tlsEnabled,
                        running = live != null,
                        usbOnly = live?.usbOnly ?: s.usbOnly,
                        // Keep the open sheet in sync if its computer was revoked elsewhere.
                        showing = showing?.takeIf { open -> s.pairedComputers.any { it.name == open.name } },
                    )
                }
                endUnreachableWait()
            }
        }
        viewModelScope.launch {
            network.collect { n ->
                setState { copy(host = n.address) }
                endUnreachableWait()
            }
        }
        viewModelScope.launch {
            pairing.browserPairing.requests.collect { r -> setState { copy(browserWait = browserWait?.copy(requests = r)) } }
        }
        viewModelScope.launch {
            localName.collect { n -> setState { copy(localName = (n as? LocalNameState.Active)?.name) } }
        }
        viewModelScope.launch {
            certificate.collect { pem -> setState { copy(certificate = pem) } }
        }
    }

    override fun onIntent(intent: ComputersIntent) {
        when (intent) {
            ComputersIntent.AskAdd -> setState { copy(nameInput = "", nameError = null) }
            is ComputersIntent.EditName -> setState { copy(nameInput = intent.text.take(60), nameError = null) }
            ComputersIntent.CancelAdd -> setState { copy(nameInput = null, nameError = null) }
            ComputersIntent.ConfirmAdd -> {
                val name = currentState.nameInput ?: return
                if (!nameIsFine(name)) return
                viewModelScope.launch {
                    val created = pairing.addComputer(name.trim())
                    setState { copy(nameInput = null, showing = created) }
                    loadPresets()
                }
            }
            ComputersIntent.ConnectInBrowser -> {
                val name = currentState.nameInput ?: return
                val url = currentState.browserUrl ?: return
                if (!nameIsFine(name)) return
                val forward = if (currentState.usbOnly) ConnectionInfo.adbForwardCommand(currentState.port) else null
                pairing.openBrowserPairing()
                setState { copy(nameInput = null, browserWait = BrowserWait(name.trim(), url, forward)) }
                waitTimeout = viewModelScope.launch {
                    delay(BrowserPairing.DEFAULT_WINDOW_MILLIS)
                    endWait(Strings.get(R.string.computers_browser_timeout))
                }
            }
            is ComputersIntent.AllowBrowser -> {
                val name = currentState.browserWait?.name ?: return
                waitTimeout?.cancel()
                // The window closes by itself once the page has the commands.
                setState { copy(browserWait = null) }
                viewModelScope.launch {
                    val connected = pairing.browserPairing.approve(intent.requestId) { request ->
                        pairingSnippets(request, pairing.addComputer(name).token)
                    }
                    val message = if (connected) R.string.computers_browser_connected else R.string.computers_browser_gone
                    if (!connected) pairing.browserPairing.close()
                    emit(ComputersEffect.Message(Strings.get(message, name)))
                }
            }
            is ComputersIntent.RefuseBrowser -> pairing.browserPairing.refuse(intent.requestId)
            ComputersIntent.CancelBrowser -> endWait(null)
            is ComputersIntent.Show -> viewModelScope.launch {
                val computer = settings.snapshot().pairedComputers.firstOrNull { it.name == intent.name } ?: return@launch
                setState { copy(showing = computer) }
                loadPresets()
            }
            ComputersIntent.HideCommand -> setState { copy(showing = null) }
            ComputersIntent.CopyCommand -> currentState.showingConnection?.let {
                emit(ComputersEffect.Copy(it.claudeCodeCommand(), Strings.get(R.string.computers_copied_command)))
            }
            ComputersIntent.CopyJson -> currentState.showingConnection?.let {
                emit(ComputersEffect.Copy(it.jsonConfig(), Strings.get(R.string.computers_copied_config)))
            }
            ComputersIntent.CopyAdbForward ->
                emit(ComputersEffect.Copy(ConnectionInfo.adbForwardCommand(currentState.port), Strings.get(R.string.home_copied_adb)))
            is ComputersIntent.CopySetup -> currentState.takeIf { it.canSetUpInOneLine }
                ?.let { setupCommand(it.showingConnection, it.certificate, intent.shell) }?.let {
                emit(ComputersEffect.Copy(it, Strings.get(R.string.computers_copied_command)))
            }
            is ComputersIntent.CopyTokenVariable -> currentState.showingConnection?.let {
                emit(ComputersEffect.Copy(it.tokenVariableCommand(intent.shell), Strings.get(R.string.computers_copied_command)))
            }
            is ComputersIntent.AskReplaceToken -> setState { copy(confirmReplace = intent.name) }
            ComputersIntent.CancelReplaceToken -> setState { copy(confirmReplace = null) }
            ComputersIntent.ConfirmReplaceToken -> {
                val name = currentState.confirmReplace ?: return
                setState { copy(confirmReplace = null) }
                viewModelScope.launch {
                    val fresh = pairing.replaceToken(name) ?: return@launch
                    setState { copy(showing = fresh) }
                    emit(ComputersEffect.Message(Strings.get(R.string.computers_new_token_message, name)))
                }
            }
            is ComputersIntent.OpenActivity -> {
                setState { copy(showing = null) }
                emit(ComputersEffect.OpenActivity(intent.name))
            }
            is ComputersIntent.SetAccess -> {
                if (intent.access == AccessLevel.Chosen) {
                    // Nothing is saved until the user picks the tools.
                    onIntent(ComputersIntent.OpenChooser(intent.name))
                    return
                }
                viewModelScope.launch { pairing.setComputerAccess(intent.name, intent.access, emptySet()) }
            }
            is ComputersIntent.SetApprovals -> viewModelScope.launch { pairing.setComputerApprovals(intent.name, intent.approvals) }
            is ComputersIntent.ApplyPreset -> viewModelScope.launch {
                // From what's on offer now, not from when the sheet opened.
                val tools = intent.preset.tools(toolChoices())
                if (tools.isNotEmpty()) {
                    pairing.setComputerAccess(intent.name, AccessLevel.Chosen, tools)
                    emit(ComputersEffect.Message(chosenToolsMessage(intent.name, tools.size)))
                }
                loadPresets()
            }
            is ComputersIntent.OpenChooser -> viewModelScope.launch {
                val computer = settings.snapshot().pairedComputers.firstOrNull { it.name == intent.name } ?: return@launch
                val groups = toolChoices()
                // Start from what it has now: its picks, or under "read only" every reading tool.
                val selected = when (computer.access) {
                    AccessLevel.Chosen -> computer.allowedTools
                    AccessLevel.ReadOnly -> groups.flatMap { it.tools }.filter { it.readOnly }.map { it.name }.toSet()
                    AccessLevel.Everything -> groups.flatMap { it.tools }.map { it.name }.toSet()
                }
                setState { copy(chooser = ToolChooser(computer.name, groups, selected)) }
            }
            is ComputersIntent.SearchChooser -> setState { copy(chooser = chooser?.copy(query = intent.query)) }
            is ComputersIntent.ToggleChoice -> setState {
                val c = chooser ?: return@setState this
                copy(chooser = c.copy(selected = if (intent.tool in c.selected) c.selected - intent.tool else c.selected + intent.tool))
            }
            is ComputersIntent.SetChoiceGroup -> setState {
                val c = chooser ?: return@setState this
                // Only what the user can see: ticking a group while searching "send" mustn't also grant read_sms.
                val names = c.visibleGroups.firstOrNull { it.id == intent.id }?.tools?.map { it.name }?.toSet().orEmpty()
                copy(chooser = c.copy(selected = if (intent.selected) c.selected + names else c.selected - names))
            }
            ComputersIntent.CancelChoices -> setState { copy(chooser = null) }
            ComputersIntent.SaveChoices -> {
                val c = currentState.chooser ?: return
                setState { copy(chooser = null) }
                viewModelScope.launch {
                    pairing.setComputerAccess(c.computer, AccessLevel.Chosen, c.selected)
                    emit(ComputersEffect.Message(chosenToolsMessage(c.computer, c.selected.size)))
                }
            }
            is ComputersIntent.AskRevoke -> setState { copy(confirmRevoke = intent.name) }
            ComputersIntent.CancelRevoke -> setState { copy(confirmRevoke = null) }
            ComputersIntent.ConfirmRevoke -> {
                val name = currentState.confirmRevoke ?: return
                setState { copy(confirmRevoke = null, showing = showing?.takeIf { it.name != name }) }
                viewModelScope.launch {
                    pairing.revokeComputer(name)
                    emit(ComputersEffect.Message(Strings.get(R.string.computers_revoked_message, name)))
                }
            }
        }
    }

    /** Whether [name] can be used for a new computer; says why not in the dialog. */
    private fun nameIsFine(name: String): Boolean {
        val error = validateComputerName(name, currentState.computers.map { it.name })
        setState { copy(nameError = error) }
        return error == null
    }

    /** The server stopped, went HTTPS or lost its address: no browser can get there any more. */
    private fun endUnreachableWait() {
        val wait = currentState.browserWait ?: return
        if (currentState.browserUrl != wait.url) endWait(Strings.get(R.string.computers_browser_unreachable))
    }

    private fun endWait(message: String?) {
        if (currentState.browserWait == null) return
        waitTimeout?.cancel()
        pairing.browserPairing.close()
        setState { copy(browserWait = null) }
        message?.let { emit(ComputersEffect.Message(it)) }
    }

    override fun onCleared() {
        if (currentState.browserWait != null) pairing.browserPairing.close()
    }

    private suspend fun loadPresets() {
        val offered = toolChoices()
        setState { copy(presets = ToolPreset.entries.associateWith { it.tools(offered) }.filterValues { it.isNotEmpty() }) }
    }
}
