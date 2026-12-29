package io.droidmcp.app.feature.computers

import io.droidmcp.app.feature.home.TrustShell

import androidx.annotation.StringRes
import io.droidmcp.app.R
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.localHost
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.core.BrowserPairing

data class ComputerUi(
    val name: String,
    val createdAt: Long,
    /** Time of this computer's latest tool call, from the activity log; null if none yet. */
    val lastUsed: Long?,
    val access: AccessLevel = AccessLevel.Everything,
    /** How many tools it may use when [access] is [AccessLevel.Chosen]. */
    val chosenCount: Int = 0,
    val approvals: ApprovalLevel = ApprovalLevel.Phone,
    /** The tools it may use when [access] is [AccessLevel.Chosen]. */
    val chosen: Set<String> = emptySet(),
)

/** A tool the user can tick for a computer. */
data class ToolChoice(
    val name: String,
    val readOnly: Boolean,
    /** Switched on on the Tools screen. */
    val enabled: Boolean = true,
)

/** Tools offered on the phone right now, grouped as on the Tools screen. [id] is stable; [title] is translated. */
data class ToolChoiceGroup(val id: String, val title: String, val tools: List<ToolChoice>)

/**
 * A ready-made choice of tools for a computer, named after what it's for. Picking one saves the
 * tools it covers at that moment, like ticking them by hand: tools allowed on the phone later
 * aren't added on their own.
 */
enum class ToolPreset(
    @StringRes private val titleRes: Int,
    private val groups: Set<String>,
    private val readOnly: Boolean = false,
) {
    Messages(R.string.computers_preset_messages, setOf("sms", "contacts", "calendar", "calllog", "notifications-reply")),
    Screen(R.string.computers_preset_screen, setOf("accessibility", "ime", "screenshot", "guide", "apps", "intent", "clipboard", "screen")),
    Files(R.string.computers_preset_files, setOf("media", "files", "downloads", "share", "camera", "qr", "mlkit")),
    /** Only looks: `toggle_wifi` or `set_volume` don't belong to checking on the phone. */
    Status(R.string.computers_preset_status, setOf("device", "screen", "settings", "network", "wifi", "bluetooth", "audio", "sensors", "keyguard"), readOnly = true),
    ;

    val title: String get() = Strings.get(titleRes)

    /** The ids of the [groups][ToolChoiceGroup.id] it draws from. */
    val groupIds: Set<String> get() = groups

    /** Pure: the tools of [offered] this preset covers. Not those switched off on the phone: picking them by hand can. */
    fun tools(offered: List<ToolChoiceGroup>): Set<String> =
        offered.filter { it.id in groups }.flatMap { it.tools }.filter { it.enabled && (it.readOnly || !readOnly) }.map { it.name }.toSet()
}

/** The "Choose tools" dialog for one computer. */
data class ToolChooser(
    val computer: String,
    val groups: List<ToolChoiceGroup>,
    val selected: Set<String>,
    val query: String = "",
) {
    /** Groups and tools matching [query]; a group whose title matches keeps all its tools. */
    val visibleGroups: List<ToolChoiceGroup>
        get() {
            val q = query.trim()
            if (q.isEmpty()) return groups
            return groups.mapNotNull { g ->
                if (g.title.contains(q, ignoreCase = true)) return@mapNotNull g
                val hits = g.tools.filter { it.name.contains(q, ignoreCase = true) }
                if (hits.isEmpty()) null else g.copy(tools = hits)
            }
        }
}

/** "Connect through its browser", waiting for the computer named [name] to open [url]. */
data class BrowserWait(
    val name: String,
    val url: String,
    /** Over USB only, the port has to be forwarded first. */
    val forwardCommand: String? = null,
    val requests: List<BrowserPairing.Request> = emptyList(),
)

data class ComputersState(
    val computers: List<ComputerUi> = emptyList(),
    /** Name field of the "Add a computer" dialog; null when the dialog is closed. */
    val nameInput: String? = null,
    val nameError: String? = null,
    /** Computer whose command is on screen (just added, or opened from the list). */
    val showing: PairedComputer? = null,
    /** Where clients connect; null without an address (the sheet then shows only the token). */
    val host: String? = null,
    /** The phone's `.local` name while it answers for it; preferred over [host], which can change. */
    val localName: String? = null,
    val port: Int = 8080,
    val tls: Boolean = false,
    /** The phone's HTTPS certificate (PEM), for the one-line setup; null over HTTP or until known. */
    val certificate: String? = null,
    val confirmRevoke: String? = null,
    /** Computer waiting for "Replace its token?" to be confirmed. */
    val confirmReplace: String? = null,
    val chooser: ToolChooser? = null,
    /** What each preset covers with the tools on offer now; those that would cover nothing are left out. */
    val presets: Map<ToolPreset, Set<String>> = emptyMap(),
    /** The server is up, so a browser can reach it. */
    val running: Boolean = false,
    val usbOnly: Boolean = false,
    val browserWait: BrowserWait? = null,
) {
    /** What to open in the computer's browser to connect it, or null when that can't work now. Not over HTTPS: see [BrowserPairing]. */
    val browserUrl: String?
        get() = (if (usbOnly) "localhost" else host)?.takeIf { running && !tls }?.let { "http://$it:$port" }

    /** The preset [computer] has exactly the tools of, or null. */
    fun presetOf(computer: ComputerUi): ToolPreset? =
        if (computer.access != AccessLevel.Chosen) null else presets.entries.firstOrNull { it.value == computer.chosen }?.key

    /** The list entry for the computer in [showing], for its access controls. */
    val showingUi: ComputerUi? get() = showing?.let { open -> computers.firstOrNull { it.name == open.name } }

    /**
     * The one-line HTTPS setup works: the sheet's address is the `.local` name or `localhost`, which
     * the certificate carries. A Wi-Fi IP address isn't in it, so Claude Code would refuse that.
     */
    val canSetUpInOneLine: Boolean get() = tls && (usbOnly || localName != null) && certificate != null

    /** Connection details for [showing], or null. */
    val showingConnection: ConnectionInfo?
        get() {
            val computer = showing ?: return null
            // USB only: nothing on Wi-Fi reaches the server. The name only over HTTPS: see localNameTarget.
            val address = if (usbOnly) "localhost" else localName?.takeIf { tls }?.let(::localHost) ?: host ?: "PHONE_IP"
            return ConnectionInfo(host = address, port = port, tls = tls, token = computer.token)
        }
}

sealed interface ComputersIntent {
    data object AskAdd : ComputersIntent
    data class EditName(val text: String) : ComputersIntent
    data object ConfirmAdd : ComputersIntent
    data object CancelAdd : ComputersIntent
    /** Connect the computer being added through its browser instead of showing the command here. */
    data object ConnectInBrowser : ComputersIntent
    data class AllowBrowser(val requestId: String) : ComputersIntent
    data class RefuseBrowser(val requestId: String) : ComputersIntent
    data object CancelBrowser : ComputersIntent
    data class Show(val name: String) : ComputersIntent
    data object HideCommand : ComputersIntent
    data object CopyCommand : ComputersIntent
    data object CopyJson : ComputersIntent
    data object CopyAdbForward : ComputersIntent
    data class CopySetup(val shell: TrustShell) : ComputersIntent
    data class CopyTokenVariable(val shell: TrustShell) : ComputersIntent
    data class AskRevoke(val name: String) : ComputersIntent
    data object ConfirmRevoke : ComputersIntent
    data object CancelRevoke : ComputersIntent
    data class AskReplaceToken(val name: String) : ComputersIntent
    data object ConfirmReplaceToken : ComputersIntent
    data object CancelReplaceToken : ComputersIntent
    data class OpenActivity(val name: String) : ComputersIntent
    data class SetAccess(val name: String, val access: AccessLevel) : ComputersIntent
    data class SetApprovals(val name: String, val approvals: ApprovalLevel) : ComputersIntent
    data class ApplyPreset(val name: String, val preset: ToolPreset) : ComputersIntent
    data class OpenChooser(val name: String) : ComputersIntent
    data class SearchChooser(val query: String) : ComputersIntent
    data class ToggleChoice(val tool: String) : ComputersIntent
    /** Tick or clear the tools of group [id] that the search shows; hidden ones stay as they are. */
    data class SetChoiceGroup(val id: String, val selected: Boolean) : ComputersIntent
    data object SaveChoices : ComputersIntent
    data object CancelChoices : ComputersIntent
}

sealed interface ComputersEffect {
    data class Copy(val text: String, val what: String) : ComputersEffect
    data class Message(val text: String) : ComputersEffect

    /** Show the activity log filtered to this computer. */
    data class OpenActivity(val name: String) : ComputersEffect
}

/** Pure: null when [name] can be used for a new computer, else why not. */
fun validateComputerName(name: String, existing: List<String>): String? {
    val trimmed = name.trim()
    return when {
        trimmed.isEmpty() -> Strings.get(R.string.computers_name_error_empty)
        trimmed.length > 40 -> Strings.get(R.string.computers_name_error_too_long, 40)
        trimmed.equals("primary", ignoreCase = true) || trimmed.equals("anonymous", ignoreCase = true) ->
            Strings.get(R.string.computers_name_error_reserved)
        trimmed.any { it.isISOControl() } -> Strings.get(R.string.computers_name_error_characters)
        existing.any { it.equals(trimmed, ignoreCase = true) } -> Strings.get(R.string.computers_name_error_taken)
        else -> null
    }
}

/** Pure: a code as the browser's page shows it, "123 456". */
fun spacedCode(code: String): String = code.chunked(3).joinToString(" ")

/** Pure: what the computer that sent [request] gets to copy, with the address its browser used. */
fun pairingSnippets(request: BrowserPairing.Request, token: String): List<BrowserPairing.Snippet> {
    val connection = ConnectionInfo(host = request.host, port = request.port, tls = false, token = token)
    return listOf(
        BrowserPairing.Snippet("Claude Code", connection.claudeCodeCommand()),
        BrowserPairing.Snippet("Codex (~/.codex/config.toml)", connection.codexConfig()),
        BrowserPairing.Snippet("VS Code (mcp.json)", connection.vsCodeConfig()),
        BrowserPairing.Snippet("JSON (mcpServers)", connection.jsonConfig()),
    )
}

/** Pure: the confirmation after saving a computer's chosen tools. */
fun chosenToolsMessage(computer: String, count: Int): String = when (count) {
    0 -> Strings.get(R.string.computers_chosen_tools_none, computer)
    else -> Strings.plural(R.plurals.computers_chosen_tools, count, computer, count)
}
