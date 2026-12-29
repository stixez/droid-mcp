package io.droidmcp.app

import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.PairingControl
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import io.droidmcp.app.feature.computers.spacedCode
import io.droidmcp.app.feature.computers.pairingSnippets
import io.droidmcp.app.feature.computers.ComputersState
import io.droidmcp.app.feature.computers.BrowserWait
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.core.BrowserPairing
import io.droidmcp.app.data.server.clientAllows
import io.droidmcp.app.data.server.needsApproval
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.data.settings.SettingsRepository
import io.droidmcp.app.feature.computers.ComputerUi
import io.droidmcp.app.feature.computers.ComputersEffect
import io.droidmcp.app.feature.computers.ComputersIntent
import io.droidmcp.app.feature.computers.ComputersViewModel
import io.droidmcp.app.feature.computers.ToolChoice
import io.droidmcp.app.data.tools.ToolCatalog
import io.droidmcp.app.feature.computers.ToolChoiceGroup
import io.droidmcp.app.feature.computers.ToolPreset
import android.content.ContextWrapper
import io.droidmcp.app.feature.computers.ToolChooser
import io.droidmcp.app.feature.computers.accessSummary
import io.droidmcp.app.feature.computers.chosenToolsMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Per-computer tool access: storage, the server's policy, and the Computers screen. */
class ComputerAccessTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    @Test fun `access survives encoding, and old entries read as everything`() {
        val list = listOf(
            PairedComputer("Laptop", "tok-0123456789abcdef", 5),
            PairedComputer("Work", "tok-fedcba9876543210", 6, AccessLevel.ReadOnly),
            PairedComputer("Kiosk", "tok-aaaaaaaaaaaaaaaa", 7, AccessLevel.Chosen, setOf("get_battery", "list_events")),
            PairedComputer("Empty", "tok-bbbbbbbbbbbbbbbb", 8, AccessLevel.Chosen, emptySet()),
        )
        assertThat(SettingsRepository.decodeComputers(SettingsRepository.encodeComputers(list))).isEqualTo(list)

        val legacy = "Old\u001ftok-cccccccccccccccc\u001f3"
        assertThat(SettingsRepository.decodeComputers(setOf(legacy)).single().access).isEqualTo(AccessLevel.Everything)
        // A level this version doesn't know falls back to the narrowest one, with its list.
        val future = "New\u001ftok-dddddddddddddddd\u001f4\u001fSomethingNew\u001fget_battery"
        val decoded = SettingsRepository.decodeComputers(setOf(future)).single()
        assertThat(decoded.access).isEqualTo(AccessLevel.Chosen)
        assertThat(decoded.allowedTools).containsExactly("get_battery")
    }

    @Test fun `approval levels survive encoding, old entries follow the phone, unknown ones ask most`() {
        val list = listOf(
            PairedComputer("Laptop", "tok-0123456789abcdef", 5, approvals = ApprovalLevel.Risky),
            PairedComputer("Kiosk", "tok-aaaaaaaaaaaaaaaa", 7, AccessLevel.Chosen, setOf("get_battery"), ApprovalLevel.Every),
        )
        assertThat(SettingsRepository.decodeComputers(SettingsRepository.encodeComputers(list))).isEqualTo(list)
        val fiveFields = "Old\u001ftok-cccccccccccccccc\u001f3\u001fReadOnly\u001f"
        assertThat(SettingsRepository.decodeComputers(setOf(fiveFields)).single().approvals).isEqualTo(ApprovalLevel.Phone)
        val future = "New\u001ftok-dddddddddddddddd\u001f4\u001fEverything\u001f\u001fSometimes"
        assertThat(SettingsRepository.decodeComputers(setOf(future)).single().approvals).isEqualTo(ApprovalLevel.Every)
    }

    @Test fun `who waits for approval`() {
        val computers = listOf(
            PairedComputer("Phone-like", "t1-0123456789abcdef", 1),
            PairedComputer("Careful", "t2-0123456789abcdef", 2, approvals = ApprovalLevel.Risky),
            PairedComputer("Kiosk", "t3-0123456789abcdef", 3, approvals = ApprovalLevel.Every),
        ).associateBy { it.name }
        // "Ask before risky actions" on: risky calls ask, except where a computer asks more.
        assertThat(needsApproval(computers, "primary", askFirst = true, risky = true)).isTrue()
        assertThat(needsApproval(computers, "primary", askFirst = true, risky = false)).isFalse()
        assertThat(needsApproval(computers, "Phone-like", askFirst = true, risky = true)).isTrue()
        assertThat(needsApproval(computers, "Kiosk", askFirst = true, risky = false)).isTrue()
        // Off: only the computers that ask on their own.
        assertThat(needsApproval(computers, "primary", askFirst = false, risky = true)).isFalse()
        assertThat(needsApproval(computers, null, askFirst = false, risky = true)).isFalse()
        assertThat(needsApproval(computers, "Phone-like", askFirst = false, risky = true)).isFalse()
        assertThat(needsApproval(computers, "Careful", askFirst = false, risky = true)).isTrue()
        assertThat(needsApproval(computers, "Careful", askFirst = false, risky = false)).isFalse()
        assertThat(needsApproval(computers, "Kiosk", askFirst = false, risky = false)).isTrue()
    }

    @Test fun `approval level is saved from the sheet and shown in the list`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(
            io.droidmcp.app.data.settings.AppSettings(pairedComputers = listOf(PairedComputer("Laptop", "t".repeat(32), 1))),
        )
        val vm = ComputersViewModel(RecordingPairing(settings), settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()))
        advanceUntilIdle()
        vm.onIntent(ComputersIntent.SetApprovals("Laptop", ApprovalLevel.Every))
        advanceUntilIdle()
        assertThat(vm.state.value.computers.single().approvals).isEqualTo(ApprovalLevel.Every)
        assertThat(io.droidmcp.app.feature.computers.approvalsSummary(ApprovalLevel.Every)).isEqualTo("Asks before every call")
        assertThat(io.droidmcp.app.feature.computers.approvalsSummary(ApprovalLevel.Phone)).isNull()
    }

    @Test fun `the server policy`() {
        val computers = listOf(
            PairedComputer("Laptop", "t1-0123456789abcdef", 1),
            PairedComputer("Work", "t2-0123456789abcdef", 2, AccessLevel.ReadOnly),
            PairedComputer("Kiosk", "t3-0123456789abcdef", 3, AccessLevel.Chosen, setOf("get_battery")),
        ).associateBy { it.name }

        assertThat(clientAllows(computers, "primary", "send_sms", readOnly = false)).isTrue()
        assertThat(clientAllows(computers, "anonymous", "send_sms", readOnly = false)).isTrue()
        assertThat(clientAllows(computers, "Laptop", "send_sms", readOnly = false)).isTrue()
        assertThat(clientAllows(computers, "Work", "send_sms", readOnly = false)).isFalse()
        assertThat(clientAllows(computers, "Work", "list_sms", readOnly = true)).isTrue()
        assertThat(clientAllows(computers, "Kiosk", "get_battery", readOnly = true)).isTrue()
        assertThat(clientAllows(computers, "Kiosk", "list_sms", readOnly = true)).isFalse()
        // A paired computer with a reserved name keeps its limits.
        val odd = mapOf("anonymous" to PairedComputer("anonymous", "t4-0123456789abcdef", 4, AccessLevel.ReadOnly))
        assertThat(clientAllows(odd, "anonymous", "send_sms", readOnly = false)).isFalse()
        // Removed a moment ago (its token may still be in flight): nothing.
        assertThat(clientAllows(computers, "Gone", "get_battery", readOnly = true)).isFalse()
    }

    @Test fun `summaries and messages`() {
        assertThat(accessSummary(ComputerUi("A", 0, null))).isEqualTo("Can use every tool")
        assertThat(accessSummary(ComputerUi("A", 0, null, AccessLevel.ReadOnly))).isEqualTo("Can only read")
        assertThat(accessSummary(ComputerUi("A", 0, null, AccessLevel.Chosen, 0))).isEqualTo("Can't use any tools")
        assertThat(accessSummary(ComputerUi("A", 0, null, AccessLevel.Chosen, 3))).isEqualTo("Can use 3 chosen tools")
        assertThat(chosenToolsMessage("A", 1)).isEqualTo("A can use 1 tool")
    }

    @Test fun `a refused tool shows as didn't run, with the reason`() {
        val outcome = io.droidmcp.app.feature.activity.callOutcome(false, "tool_not_allowed: Tool 'send_sms' is not available to this client")
        assertThat(outcome).isEqualTo(io.droidmcp.app.feature.activity.CallOutcome.NotAnswered)
    }

    @Test fun `chooser search keeps whole groups whose title matches`() {
        val chooser = ToolChooser(
            "A",
            listOf(
                ToolChoiceGroup("calendar", "Calendar", listOf(ToolChoice("list_events", true), ToolChoice("create_event", false))),
                ToolChoiceGroup("device", "Device", listOf(ToolChoice("get_battery", true))),
            ),
            selected = emptySet(),
            query = "calendar",
        )
        assertThat(chooser.visibleGroups.single().tools).hasSize(2)
        assertThat(chooser.copy(query = "battery").visibleGroups.single().tools.map { it.name }).containsExactly("get_battery")
        assertThat(chooser.copy(query = "zzz").visibleGroups).isEmpty()
    }

    private class RecordingPairing(private val settings: FakeSettingsStore) : PairingControl {
        override val browserPairing = BrowserPairing()
        override fun openBrowserPairing() = browserPairing.open()
        val accessCalls = mutableListOf<Triple<String, AccessLevel, Set<String>>>()
        override suspend fun addComputer(name: String) = error("unused")
        override suspend fun revokeComputer(name: String) = Unit
        override suspend fun replaceToken(name: String) = error("unused")
        override suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>) {
            accessCalls += Triple(name, access, tools)
            settings.update { s ->
                s.copy(pairedComputers = s.pairedComputers.map { if (it.name == name) it.copy(access = access, allowedTools = tools) else it })
            }
        }
        override suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel) {
            settings.update { s ->
                s.copy(pairedComputers = s.pairedComputers.map { if (it.name == name) it.copy(approvals = approvals) else it })
            }
        }
    }

    private val groups = listOf(
        ToolChoiceGroup("calendar", "Calendar", listOf(ToolChoice("list_events", true), ToolChoice("create_event", false))),
        ToolChoiceGroup("device", "Device", listOf(ToolChoice("get_battery", true))),
    )

    @Test fun `read only is saved at once, chosen only after picking`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(
            io.droidmcp.app.data.settings.AppSettings(pairedComputers = listOf(PairedComputer("Laptop", "t".repeat(32), 1))),
        )
        val pairing = RecordingPairing(settings)
        val vm = ComputersViewModel(
            pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()),
            toolChoices = { groups },
        )
        advanceUntilIdle()

        vm.onIntent(ComputersIntent.SetAccess("Laptop", AccessLevel.ReadOnly))
        advanceUntilIdle()
        assertThat(pairing.accessCalls.single()).isEqualTo(Triple("Laptop", AccessLevel.ReadOnly, emptySet<String>()))
        assertThat(vm.state.value.computers.single().access).isEqualTo(AccessLevel.ReadOnly)

        // "Only tools I choose" opens the list, starting from what read-only allowed.
        vm.onIntent(ComputersIntent.SetAccess("Laptop", AccessLevel.Chosen))
        advanceUntilIdle()
        assertThat(pairing.accessCalls).hasSize(1)
        assertThat(vm.state.value.chooser?.selected).containsExactly("list_events", "get_battery")

        // While searching, a group tick changes only the tools shown: list_events stays.
        vm.onIntent(ComputersIntent.SearchChooser("create"))
        vm.onIntent(ComputersIntent.SetChoiceGroup("calendar", selected = true))
        assertThat(vm.state.value.chooser?.selected).containsExactly("list_events", "get_battery", "create_event")
        vm.onIntent(ComputersIntent.SetChoiceGroup("calendar", selected = false))
        assertThat(vm.state.value.chooser?.selected).containsExactly("list_events", "get_battery")
        vm.onIntent(ComputersIntent.SearchChooser(""))

        vm.onIntent(ComputersIntent.SetChoiceGroup("calendar", selected = false))
        vm.onIntent(ComputersIntent.ToggleChoice("create_event"))
        assertThat(vm.state.value.chooser?.selected).containsExactly("get_battery", "create_event")
        vm.onIntent(ComputersIntent.SaveChoices)
        advanceUntilIdle()
        assertThat(pairing.accessCalls.last()).isEqualTo(Triple("Laptop", AccessLevel.Chosen, setOf("get_battery", "create_event")))
        assertThat(vm.state.value.chooser).isNull()
        assertThat(vm.state.value.computers.single().chosenCount).isEqualTo(2)
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.Message("Laptop can use 2 tools"))
    }

    @Test fun `cancelling the chooser changes nothing`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(
            io.droidmcp.app.data.settings.AppSettings(pairedComputers = listOf(PairedComputer("Laptop", "t".repeat(32), 1))),
        )
        val pairing = RecordingPairing(settings)
        val vm = ComputersViewModel(
            pairing, settings, MutableStateFlow(LocalNetwork(null, onWifi = false)), MutableStateFlow(emptyMap()),
            toolChoices = { groups },
        )
        advanceUntilIdle()
        vm.onIntent(ComputersIntent.SetAccess("Laptop", AccessLevel.Chosen))
        advanceUntilIdle()
        // From "every tool", everything starts ticked.
        assertThat(vm.state.value.chooser?.selected).containsExactly("list_events", "create_event", "get_battery")
        vm.onIntent(ComputersIntent.CancelChoices)
        advanceUntilIdle()
        assertThat(pairing.accessCalls).isEmpty()
        assertThat(vm.state.value.computers.single().access).isEqualTo(AccessLevel.Everything)
    }

    private val presetGroups = listOf(
        ToolChoiceGroup("sms", "Messages", listOf(ToolChoice("read_messages", true), ToolChoice("send_message", false))),
        ToolChoiceGroup("calls", "Calls", listOf(ToolChoice("make_call", false))),
        ToolChoiceGroup("audio", "Sound", listOf(ToolChoice("get_audio_devices", true), ToolChoice("set_volume", false))),
    )

    @Test fun `a preset covers its groups' tools, and phone status only those that read`() {
        assertThat(ToolPreset.Messages.tools(presetGroups)).containsExactly("read_messages", "send_message")
        assertThat(ToolPreset.Status.tools(presetGroups)).containsExactly("get_audio_devices")
        assertThat(ToolPreset.Files.tools(presetGroups)).isEmpty()
        // Nor is one the user switched off on the Tools screen.
        val off = listOf(ToolChoiceGroup("sms", "Messages", listOf(ToolChoice("read_messages", true), ToolChoice("send_message", false, enabled = false))))
        assertThat(ToolPreset.Messages.tools(off)).containsExactly("read_messages")
        // Placing calls is never part of a set: it has to be picked by hand.
        ToolPreset.entries.forEach { assertThat(it.tools(presetGroups)).doesNotContain("make_call") }
    }

    @Test fun `presets draw from groups that exist`() {
        val ids = ToolCatalog(ContextWrapper(null)) { null }.groups.map { it.id }
        ToolPreset.entries.forEach { assertThat(ids).containsAtLeastElementsIn(it.groupIds) }
    }

    @Test fun `picking a preset saves its tools at once and shows as chosen`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(
            io.droidmcp.app.data.settings.AppSettings(pairedComputers = listOf(PairedComputer("Laptop", "t".repeat(32), 1))),
        )
        val pairing = RecordingPairing(settings)
        val vm = ComputersViewModel(
            pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()),
            toolChoices = { presetGroups },
        )
        advanceUntilIdle()
        vm.onIntent(ComputersIntent.Show("Laptop"))
        advanceUntilIdle()
        // Sets with nothing to offer aren't shown.
        assertThat(vm.state.value.presets.keys).containsExactly(ToolPreset.Messages, ToolPreset.Status)
        assertThat(vm.state.value.presetOf(vm.state.value.computers.single())).isNull()

        vm.onIntent(ComputersIntent.ApplyPreset("Laptop", ToolPreset.Messages))
        advanceUntilIdle()
        assertThat(pairing.accessCalls.single()).isEqualTo(Triple("Laptop", AccessLevel.Chosen, setOf("read_messages", "send_message")))
        assertThat(vm.state.value.presetOf(vm.state.value.computers.single())).isEqualTo(ToolPreset.Messages)
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.Message("Laptop can use 2 tools"))

        // A set that covers nothing changes nothing, rather than taking every tool away.
        vm.onIntent(ComputersIntent.ApplyPreset("Laptop", ToolPreset.Files))
        advanceUntilIdle()
        assertThat(pairing.accessCalls).hasSize(1)
    }

    // ---- Connect through the browser

    private class AddingPairing(private val settings: FakeSettingsStore) : PairingControl {
        override val browserPairing = BrowserPairing()
        val added = mutableListOf<String>()
        override fun openBrowserPairing() = browserPairing.open()
        override suspend fun addComputer(name: String): PairedComputer {
            added += name
            val computer = PairedComputer(name, "token-of-$name-0123456789", 1)
            settings.update { it.copy(pairedComputers = it.pairedComputers + computer) }
            return computer
        }
        override suspend fun revokeComputer(name: String) = Unit
        override suspend fun replaceToken(name: String) = error("unused")
        override suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>) = Unit
        override suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel) = Unit
    }

    private fun running(tls: Boolean = false, usbOnly: Boolean = false) =
        ServerStatus.Running(port = if (tls) 8443 else 8080, tls = tls, token = "x", toolCount = 1, startedAt = 0, usbOnly = usbOnly)

    @Test fun `the browser is offered only while a browser can get there safely`() {
        val up = ComputersState(host = "10.0.0.2", running = true)
        assertThat(up.browserUrl).isEqualTo("http://10.0.0.2:8080")
        assertThat(up.copy(running = false).browserUrl).isNull()
        assertThat(up.copy(tls = true).browserUrl).isNull()
        assertThat(up.copy(host = null).browserUrl).isNull()
        assertThat(up.copy(host = null, usbOnly = true).browserUrl).isEqualTo("http://localhost:8080")
    }

    @Test fun `waiting for the browser opens the window, and cancelling or timing out closes it`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val pairing = AddingPairing(settings)
        val vm = ComputersViewModel(pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()), MutableStateFlow(running()))
        runCurrent()
        vm.onIntent(ComputersIntent.AskAdd)
        vm.onIntent(ComputersIntent.ConnectInBrowser)
        // A name first.
        assertThat(vm.state.value.nameError).isNotNull()
        assertThat(vm.state.value.browserWait).isNull()

        vm.onIntent(ComputersIntent.EditName(" Laptop "))
        vm.onIntent(ComputersIntent.ConnectInBrowser)
        runCurrent()
        assertThat(vm.state.value.nameInput).isNull()
        assertThat(vm.state.value.browserWait).isEqualTo(BrowserWait("Laptop", "http://10.0.0.2:8080"))
        vm.onIntent(ComputersIntent.CancelBrowser)
        assertThat(vm.state.value.browserWait).isNull()

        vm.onIntent(ComputersIntent.AskAdd)
        vm.onIntent(ComputersIntent.EditName("Laptop"))
        vm.onIntent(ComputersIntent.ConnectInBrowser)
        advanceTimeBy(BrowserPairing.DEFAULT_WINDOW_MILLIS + 1)
        assertThat(vm.state.value.browserWait).isNull()
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.Message("No computer was allowed in time"))
        assertThat(pairing.added).isEmpty()
    }

    @Test fun `it ends when the server stops`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val status = MutableStateFlow<ServerStatus>(running(usbOnly = true))
        val vm = ComputersViewModel(AddingPairing(settings), settings, MutableStateFlow(LocalNetwork(null, onWifi = false)), MutableStateFlow(emptyMap()), status)
        runCurrent()
        vm.onIntent(ComputersIntent.AskAdd)
        vm.onIntent(ComputersIntent.EditName("Laptop"))
        vm.onIntent(ComputersIntent.ConnectInBrowser)
        runCurrent()
        assertThat(vm.state.value.browserWait?.forwardCommand).isEqualTo("adb forward tcp:8080 tcp:8080")
        status.value = ServerStatus.Stopped
        runCurrent()
        assertThat(vm.state.value.browserWait).isNull()
    }

    @Test fun `a page that's gone adds no computer`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val pairing = AddingPairing(settings)
        val vm = ComputersViewModel(pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()), MutableStateFlow(running()))
        runCurrent()
        vm.onIntent(ComputersIntent.AskAdd)
        vm.onIntent(ComputersIntent.EditName("Laptop"))
        vm.onIntent(ComputersIntent.ConnectInBrowser)
        vm.onIntent(ComputersIntent.AllowBrowser("gone"))
        runCurrent()
        assertThat(pairing.added).isEmpty()
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.Message("That page is no longer waiting. Start again to connect Laptop"))
    }

    @Test fun `with USB only a computer's command uses localhost`() {
        val state = ComputersState(showing = PairedComputer("Laptop", "token-0123456789abcdef", createdAt = 0), host = "10.0.0.2")
        assertThat(state.showingConnection?.url).isEqualTo("http://10.0.0.2:8080/mcp")
        assertThat(state.copy(usbOnly = true).showingConnection?.url).isEqualTo("http://localhost:8080/mcp")
        // The certificate names localhost, so the one-line HTTPS setup works too.
        assertThat(state.copy(usbOnly = true, tls = true, certificate = "pem").canSetUpInOneLine).isTrue()
        assertThat(state.copy(tls = true, certificate = "pem").canSetUpInOneLine).isFalse()
    }

    @Test fun `the computer gets commands for the address its browser used`() {
        val request = BrowserPairing.Request("id", "012345", "10.0.0.7", host = "localhost", port = 9090)
        val snippets = pairingSnippets(request, "token-0123456789abcdef")
        assertThat(snippets.first().text)
            .isEqualTo("claude mcp add --transport http phone http://localhost:9090/mcp --header \"Authorization: Bearer token-0123456789abcdef\"")
        assertThat(snippets.all { "http://localhost:9090/mcp" in it.text && "token-0123456789abcdef" in it.text }).isTrue()
        assertThat(spacedCode("012345")).isEqualTo("012 345")
    }
}
