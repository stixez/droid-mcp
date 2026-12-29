package io.droidmcp.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent

import android.content.ContextWrapper

import io.droidmcp.core.ToolAnnotations

import io.droidmcp.core.ToolCallRequest

import io.droidmcp.app.confirm.ConfirmationCenter

import kotlinx.coroutines.flow.filterNotNull
import io.droidmcp.app.feature.activity.CallOutcome
import io.droidmcp.app.confirm.activeApprovals
import io.droidmcp.app.feature.computers.ComputersEffect
import io.droidmcp.audit.AuditQuery
import io.droidmcp.audit.AuditExport
import io.droidmcp.audit.ToolCallStats
import io.droidmcp.app.feature.activity.statsSummary
import io.droidmcp.app.feature.activity.toolStatsLine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import com.google.common.truth.Truth.assertThat
import io.droidmcp.app.confirm.ApprovalPolicy
import io.droidmcp.app.confirm.ApprovalScope
import io.droidmcp.app.data.server.LocalNetwork
import io.droidmcp.app.data.server.PairingControl
import io.droidmcp.core.BrowserPairing
import io.droidmcp.app.data.settings.PairedComputer
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.ApprovalLevel
import io.droidmcp.app.feature.computers.ComputersIntent
import io.droidmcp.app.feature.computers.ComputersViewModel
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.settings.AppSettings
import io.droidmcp.app.data.settings.SettingsStore
import io.droidmcp.app.data.settings.ThemeMode
import io.droidmcp.app.data.update.UpdateChecker
import io.droidmcp.app.feature.activity.ActivityEffect
import io.droidmcp.app.feature.activity.ActivityFilter
import io.droidmcp.app.feature.activity.ActivityIntent
import io.droidmcp.app.feature.activity.ActivityLog
import io.droidmcp.app.feature.activity.ActivityViewModel
import io.droidmcp.app.feature.home.HomeEffect
import io.droidmcp.app.feature.home.HomeIntent
import io.droidmcp.app.feature.home.HomeViewModel
import io.droidmcp.app.feature.home.Route
import io.droidmcp.app.feature.settings.SettingsEffect
import io.droidmcp.app.feature.settings.SettingsIntent
import io.droidmcp.app.feature.settings.SettingsViewModel
import io.droidmcp.app.feature.setup.SetupEffect
import io.droidmcp.app.feature.setup.SetupIntent
import io.droidmcp.app.feature.setup.SetupViewModel
import io.droidmcp.app.feature.tools.ToolsIntent
import io.droidmcp.app.feature.tools.ToolsViewModel
import io.droidmcp.core.ToolCallAudit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelTest {

    private val dispatcher = StandardTestDispatcher()

    @Before fun setUp() = Dispatchers.setMain(dispatcher)

    @After fun tearDown() = Dispatchers.resetMain()

    private fun TestScope.home(
        server: FakeServer = FakeServer(),
        settings: FakeSettingsStore = FakeSettingsStore(),
        network: LocalNetwork = LocalNetwork("192.168.1.7", onWifi = true),
        calls: List<ToolCallAudit> = emptyList(),
    ) = HomeViewModel(
        server = server,
        settings = settings,
        permissions = FakePermissions(setOf("notifications")),
        network = MutableStateFlow(network),
        recentCalls = MutableStateFlow(calls),
        essentials = listOf("notifications", "screen_control"),
        now = { 1_000_000_000_000L },
    ).also { advanceUntilIdle() }

    @Test fun `home generates a token and builds the command`() = runTest(dispatcher) {
        val vm = home()
        val state = vm.state.value
        assertThat(state.token).isEqualTo("token-0123456789abcdef")
        assertThat(state.configText).contains("http://192.168.1.7:8080/mcp")
        assertThat(state.missingEssentials).containsExactly("screen_control")
    }

    @Test fun `home toggles the server`() = runTest(dispatcher) {
        val server = FakeServer()
        val vm = home(server = server)
        vm.onIntent(HomeIntent.ToggleServer)
        advanceUntilIdle()
        assertThat(server.calls).containsExactly("start")
        assertThat(vm.state.value.status).isEqualTo(ServerStatus.Starting)
        vm.onIntent(HomeIntent.ToggleServer)
        advanceUntilIdle()
        assertThat(server.calls).containsExactly("start", "stop").inOrder()
    }

    @Test fun `home serves on this network when asked`() = runTest(dispatcher) {
        val server = FakeServer()
        server.status.value = ServerStatus.Paused("Paused: \"Cafe\" is new", canServeHere = true)
        val vm = home(server = server)
        vm.onIntent(HomeIntent.ServeOnThisNetwork)
        assertThat(server.calls).containsExactly("serveOnThisNetwork")
    }

    @Test fun `home falls back to usb without a wifi address`() = runTest(dispatcher) {
        val vm = home(network = LocalNetwork(null, onWifi = false))
        assertThat(vm.state.value.route).isEqualTo(Route.Usb)
        assertThat(vm.state.value.connection?.host).isEqualTo("localhost")
    }

    @Test fun `a pause while closed offers background location once`() = runTest(dispatcher) {
        val server = FakeServer()
        val vm = home(server = server)
        advanceUntilIdle()
        assertThat(vm.state.value.pausedWhileClosed).isFalse()

        server.pausedWhileClosed.value = true
        advanceUntilIdle()
        assertThat(vm.state.value.pausedWhileClosed).isTrue()

        vm.onIntent(HomeIntent.AllowBackgroundLocation)
        val effect = vm.effects.first() as HomeEffect.LaunchGrant
        assertThat(effect.capability.id).isEqualTo(Capabilities.BACKGROUND_LOCATION.id)
        advanceUntilIdle()
        assertThat(vm.state.value.pausedWhileClosed).isFalse()
        // Setup never lists it.
        assertThat(Capabilities.all.map { it.id }).doesNotContain(Capabilities.BACKGROUND_LOCATION.id)
    }

    @Test fun `copy emits the full command`() = runTest(dispatcher) {
        val vm = home()
        vm.onIntent(HomeIntent.CopyConfig)
        val effect = vm.effects.first() as HomeEffect.Copy
        assertThat(effect.text).contains("Bearer token-0123456789abcdef")
        assertThat(effect.sensitive).isTrue()
    }

    @Test fun `home counts today's calls`() = runTest(dispatcher) {
        val now = 1_000_000_000_000L
        val calls = listOf(
            ToolCallAudit(now - 1_000, "read_calendar", "primary", null, true, null, 12),
            ToolCallAudit(now - 3 * 86_400_000L, "get_device_info", "primary", null, true, null, 3),
        )
        val vm = home(calls = calls)
        assertThat(vm.state.value.callsToday).isEqualTo(1)
        assertThat(vm.state.value.lastCall?.toolName).isEqualTo("read_calendar")
    }

    @Test fun `setup finish marks setup complete`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = SetupViewModel(firstRun = true, permissions = FakePermissions(), settings = settings, background = dispatcher)
        advanceUntilIdle()
        vm.onIntent(SetupIntent.Finish)
        advanceUntilIdle()
        assertThat(settings.state.value.setupCompleted).isTrue()
        assertThat(vm.effects.first()).isEqualTo(SetupEffect.Finished)
    }

    @Test fun `setup keeps offering the rest of a partly allowed capability`() = runTest(dispatcher) {
        val permissions = FakePermissions(setOf(Capabilities.CONTACTS)).apply { partial.value = setOf(Capabilities.CONTACTS) }
        val vm = SetupViewModel(firstRun = false, permissions = permissions, settings = FakeSettingsStore(), background = dispatcher)
        advanceUntilIdle()
        val rows = vm.state.value.sections.flatMap { it.items }
        assertThat(rows.filter { it.partial }.map { it.capability.id }).containsExactly(Capabilities.CONTACTS)
        vm.onIntent(SetupIntent.GrantMore(Capabilities.CONTACTS))
        val launch = vm.effects.first() as SetupEffect.LaunchGrant
        assertThat(launch.method).isEqualTo(Capabilities.get(Capabilities.CONTACTS).grantMore)
    }

    @Test fun `setup refresh asks the permission source`() = runTest(dispatcher) {
        val permissions = FakePermissions()
        val vm = SetupViewModel(firstRun = false, permissions = permissions, settings = FakeSettingsStore(), background = dispatcher)
        vm.onIntent(SetupIntent.Refresh)
        assertThat(permissions.refreshes).isEqualTo(1)
    }

    @Test fun `settings rejects a bad port and saves a good one`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = SettingsViewModel(settings, FakeServer(), "1.0")
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.EditPort("80"))
        vm.onIntent(SettingsIntent.SavePort)
        assertThat(vm.state.value.portError).isNotNull()
        vm.onIntent(SettingsIntent.EditPort("9a0b01"))
        assertThat(vm.state.value.portInput).isEqualTo("9001")
        vm.onIntent(SettingsIntent.SavePort)
        advanceUntilIdle()
        assertThat(settings.state.value.port).isEqualTo(9001)
        assertThat(vm.state.value.portChanged).isFalse()
    }

    @Test fun `settings theme choice is saved`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = SettingsViewModel(settings, FakeServer(), "1.0")
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.SetThemeMode(ThemeMode.Dark))
        advanceUntilIdle()
        assertThat(settings.state.value.themeMode).isEqualTo(ThemeMode.Dark)
        assertThat(vm.state.value.themeMode).isEqualTo(ThemeMode.Dark)
    }

    @Test fun `home hint dismissal is remembered`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = home(settings = settings)
        vm.onIntent(HomeIntent.DismissEssentialsHint)
        advanceUntilIdle()
        assertThat(settings.state.value.essentialsHintDismissed).isTrue()
        assertThat(vm.state.value.essentialsHintDismissed).isTrue()
    }

    @Test fun `settings rotate token replaces it`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(AppSettings(token = "old-token-0123456789"))
        val server = FakeServer()
        val vm = SettingsViewModel(settings, server, "1.0")
        vm.onIntent(SettingsIntent.AskRotateToken)
        assertThat(vm.state.value.confirmRotate).isTrue()
        vm.onIntent(SettingsIntent.ConfirmRotateToken)
        advanceUntilIdle()
        assertThat(settings.state.value.token).isEqualTo("rotated-0123456789abcdef")
        assertThat(server.calls).containsExactly("restartIfRunning")
        assertThat(vm.state.value.confirmRotate).isFalse()
    }

    @Test fun `tools toggles go to the server and persist behaviour switches`() = runTest(dispatcher) {
        val server = FakeServer()
        val settings = FakeSettingsStore()
        val vm = ToolsViewModel(server, settings, FakePermissions(), resolve = { _, _ -> emptyList() }, resolveDispatcher = dispatcher)
        advanceUntilIdle()
        assertThat(vm.state.value.loading).isFalse()
        vm.onIntent(ToolsIntent.SetToolEnabled("send_message", false))
        assertThat(server.toggled).containsExactly(setOf("send_message") to false)
        vm.onIntent(ToolsIntent.SetReadOnly(true))
        advanceUntilIdle()
        assertThat(settings.state.value.readOnly).isTrue()
        assertThat(vm.state.value.readOnly).isTrue()
    }

    /** Fake log that applies [AuditQuery] like the Room query does, and records what was asked. */
    private class FakeActivityLog(rows: List<ToolCallAudit>) : ActivityLog {
        val rows = MutableStateFlow(rows)
        val queries = mutableListOf<AuditQuery>()
        val exports = mutableListOf<AuditQuery>()
        /** Queries that throw, like Room does for a pattern SQLite rejects. */
        var failWhen: (AuditQuery) -> Boolean = { false }
        private fun List<ToolCallAudit>.matching(query: AuditQuery) = filter { r ->
            (query.client == null || r.clientLabel == query.client) &&
                (query.tool == null || r.toolName == query.tool) &&
                (query.success == null || r.success == query.success) &&
                (query.text == null || r.toolName.contains(query.text!!, ignoreCase = true))
        }
        override fun observe(query: AuditQuery, limit: Int): Flow<List<ToolCallAudit>> {
            queries += query
            if (failWhen(query)) return flow { throw IllegalStateException("LIKE or GLOB pattern too complex") }
            return this.rows.map { all -> all.matching(query).take(limit) }
        }
        override suspend fun find(query: AuditQuery): List<ToolCallAudit> {
            exports += query
            return rows.value.matching(query).reversed()
        }
        override fun observeStats(query: AuditQuery): Flow<List<ToolCallStats>> = rows.map { all ->
            all.matching(query).groupBy { it.toolName }.map { (name, calls) ->
                ToolCallStats(name, calls.size, calls.count { !it.success }, calls.sumOf { it.durationMs } / calls.size)
            }.sortedByDescending { it.calls }
        }
        override fun observeClients(): Flow<List<String?>> = rows.map { all -> all.map { it.clientLabel }.distinct() }
        override fun observeToolNames(): Flow<List<String>> = rows.map { all -> all.map { it.toolName }.distinct().sorted() }
        override suspend fun clear() { rows.value = emptyList() }
    }

    @Test fun `activity separates failures from calls that didn't run, and clears`() = runTest(dispatcher) {
        val log = FakeActivityLog(
            listOf(
                ToolCallAudit(4, "tap", "Laptop", "{}", false, "tool_call_declined: Nobody answered on the phone within 60 s. It did not run.", 0),
                ToolCallAudit(3, "send_message", "primary", "{}", false, "tool_call_declined: The user didn't approve 'send_message'", 5),
                ToolCallAudit(2, "read_file", "primary", "{}", false, "file_not_found", 3),
                ToolCallAudit(1, "read_calendar", "Laptop", "{}", true, null, 9),
            ),
        )
        val vm = ActivityViewModel(log)
        advanceUntilIdle()
        assertThat(vm.state.value.items.map { it.outcome })
            .containsExactly(CallOutcome.NotAnswered, CallOutcome.Declined, CallOutcome.Failed, CallOutcome.Succeeded).inOrder()
        assertThat(vm.state.value.clients).containsExactly("Laptop", "primary").inOrder()
        vm.onIntent(ActivityIntent.SetFilter(ActivityFilter.Failed))
        advanceUntilIdle()
        assertThat(vm.state.value.visible.map { it.toolName }).containsExactly("read_file")
        vm.onIntent(ActivityIntent.SetFilter(ActivityFilter.NotRun))
        advanceUntilIdle()
        assertThat(vm.state.value.visible.map { it.toolName }).containsExactly("tap", "send_message").inOrder()
        assertThat(vm.state.value.visible.first().reason).isEqualTo("Nobody answered on the phone within 60 s. It did not run.")
        vm.onIntent(ActivityIntent.AskClear)
        vm.onIntent(ActivityIntent.ConfirmClear)
        advanceUntilIdle()
        assertThat(vm.state.value.items).isEmpty()
        assertThat(vm.state.value.logEmpty).isTrue()
        assertThat(vm.effects.take(2).toList())
            .containsExactly(ActivityEffect.DeleteExports, ActivityEffect.Message("Activity cleared")).inOrder()
    }

    @Test fun `activity filters by computer, tool and search in the query`() = runTest(dispatcher) {
        val log = FakeActivityLog(
            listOf(
                ToolCallAudit(3, "send_message", "Desktop", "{}", true, null, 5),
                ToolCallAudit(2, "read_calendar", "Laptop", "{}", true, null, 9),
                ToolCallAudit(1, "send_message", "Laptop", "{}", true, null, 9),
            ),
        )
        val vm = ActivityViewModel(log, searchDebounceMs = 100)
        advanceUntilIdle()
        vm.onIntent(ActivityIntent.SetClient("Laptop"))
        vm.onIntent(ActivityIntent.SetTool("send_message"))
        advanceUntilIdle()
        assertThat(vm.state.value.items.map { it.timestamp }).containsExactly(1L)
        vm.onIntent(ActivityIntent.ClearFilters)
        vm.onIntent(ActivityIntent.SetSearchOpen(true))
        vm.onIntent(ActivityIntent.SetSearch("cal"))
        advanceUntilIdle()
        assertThat(vm.state.value.items.map { it.toolName }).containsExactly("read_calendar")
        assertThat(log.queries.last()).isEqualTo(AuditQuery(text = "cal"))
        vm.onIntent(ActivityIntent.SetSearch("x".repeat(10_000)))
        assertThat(vm.state.value.search).hasLength(200)
    }

    @Test fun `a computer's activity never shows other computers' calls`() = runTest(dispatcher) {
        val log = FakeActivityLog(
            listOf(
                ToolCallAudit(2, "send_message", "Desktop", "{}", true, null, 5),
                ToolCallAudit(1, "read_calendar", "Laptop", "{}", true, null, 9),
            ),
        )
        val vm = ActivityViewModel(log, lockedClient = "Laptop")
        advanceUntilIdle()
        assertThat(vm.state.value.items.map { it.client }).containsExactly("Laptop")
        vm.onIntent(ActivityIntent.SetClient(null))
        vm.onIntent(ActivityIntent.SetTool("send_message"))
        vm.onIntent(ActivityIntent.ClearFilters)
        advanceUntilIdle()
        assertThat(vm.state.value.client).isEqualTo("Laptop")
        assertThat(vm.state.value.filtered).isFalse()
        assertThat(vm.state.value.items.map { it.client }).containsExactly("Laptop")
        vm.onIntent(ActivityIntent.Export(csv = false))
        advanceUntilIdle()
        assertThat(log.exports.single().client).isEqualTo("Laptop")
        val shared = vm.effects.first() as ActivityEffect.Share
        assertThat(shared.text).contains("\"client_label\":\"Laptop\"")
        assertThat(shared.text).doesNotContain("Desktop")
        vm.onIntent(ActivityIntent.AskClear)
        vm.onIntent(ActivityIntent.ConfirmClear)
        advanceUntilIdle()
        assertThat(log.rows.value).hasSize(2)
    }

    @Test fun `activity totals ignore the status chip, and export follows it`() = runTest(dispatcher) {
        val log = FakeActivityLog(
            listOf(
                ToolCallAudit(4, "tap", "Laptop", "{}", false, "tool_call_declined: The user didn't approve 'tap'", 0),
                ToolCallAudit(3, "read_file", "Laptop", "{\"path\":\"=cmd\"}", false, "file_not_found", 30),
                ToolCallAudit(2, "read_file", "Laptop", "{}", true, null, 10),
                ToolCallAudit(1, "read_file", "Laptop", "{}", true, null, 20),
            ),
        )
        val vm = ActivityViewModel(log)
        advanceUntilIdle()
        val stats = vm.state.value.stats!!
        assertThat(stats.calls).isEqualTo(4)
        assertThat(stats.failures).isEqualTo(2)
        assertThat(stats.successPercent).isEqualTo(50)
        assertThat(stats.tools.first().toolName).isEqualTo("read_file")
        assertThat(statsSummary(stats)).isEqualTo("4 calls · 50% succeeded · 15 ms average")
        assertThat(toolStatsLine(stats.tools.first())).isEqualTo("3 calls · 1 failed · 20 ms")

        vm.onIntent(ActivityIntent.SetFilter(ActivityFilter.Failed))
        advanceUntilIdle()
        assertThat(vm.state.value.stats!!.calls).isEqualTo(4)
        vm.onIntent(ActivityIntent.Export(csv = true))
        advanceUntilIdle()
        val csv = (vm.effects.first() as ActivityEffect.Share).text
        val lines = csv.trimEnd().split("\r\n")
        assertThat(lines.first()).isEqualTo("time,tool,client,success,duration_ms,error,arguments")
        // Only the real failure: the declined tap is "didn't run", not failed.
        assertThat(lines).hasSize(2)
        assertThat(lines[1]).startsWith("1970-01-01T00:00:00.003Z,read_file,Laptop,false,30,file_not_found,")
        assertThat(lines[1]).endsWith("\"{\"\"path\"\":\"\"=cmd\"\"}\"")

        vm.onIntent(ActivityIntent.SetTool("nothing"))
        vm.onIntent(ActivityIntent.Export(csv = false))
        advanceUntilIdle()
        assertThat(vm.effects.first()).isEqualTo(ActivityEffect.Message("No calls match these filters"))
    }

    @Test fun `exports escape JSON and keep formulas out of spreadsheets`() {
        val rows = listOf(ToolCallAudit(0, "type_text", null, "{\"text\":\"a\\\"b\\nc\"}", false, "=HYPERLINK(\"x\")", 1))
        val json = AuditExport.json(rows)
        assertThat(Json.parseToJsonElement(json).jsonArray.single().jsonObject["arguments_json"]!!.jsonPrimitive.content)
            .isEqualTo("{\"text\":\"a\\\"b\\nc\"}")
        assertThat(json).contains("\"client_label\":null")
        val row = AuditExport.csv(rows).split("\r\n")[1]
        assertThat(row).contains(",\"'=HYPERLINK(\"\"x\"\")\",")
        assertThat(row.split(",")[2]).isEmpty()
    }

    @Test fun `a failed query doesn't stop later ones`() = runTest(dispatcher) {
        val log = FakeActivityLog(listOf(ToolCallAudit(1, "read_calendar", "Laptop", "{}", true, null, 9)))
        log.failWhen = { it.text == "bad" }
        val vm = ActivityViewModel(log, searchDebounceMs = 100)
        advanceUntilIdle()
        vm.onIntent(ActivityIntent.SetSearchOpen(true))
        vm.onIntent(ActivityIntent.SetSearch("bad"))
        advanceUntilIdle()
        assertThat(vm.state.value.error).isNotNull()
        vm.onIntent(ActivityIntent.SetSearch("cal"))
        advanceUntilIdle()
        assertThat(vm.state.value.error).isNull()
        assertThat(vm.state.value.items.map { it.toolName }).containsExactly("read_calendar")
    }

    @Test fun `activity keeps loading until it knows whether the log is empty`() = runTest(dispatcher) {
        val clients = MutableStateFlow<List<String?>?>(null)
        val log = object : ActivityLog by FakeActivityLog(listOf(ToolCallAudit(1, "vibrate", "primary", null, true, null, 1))) {
            override fun observeClients(): Flow<List<String?>> = clients.filterNotNull()
        }
        val vm = ActivityViewModel(log)
        advanceUntilIdle()
        assertThat(vm.state.value.items).hasSize(1)
        assertThat(vm.state.value.loading).isTrue()
        clients.value = listOf("primary")
        advanceUntilIdle()
        assertThat(vm.state.value.loading).isFalse()
        assertThat(vm.state.value.logEmpty).isFalse()
    }

    @Test fun `activity shows an error instead of spinning when the log can't be read`() = runTest(dispatcher) {
        val log = FakeActivityLog(emptyList()).apply { failWhen = { true } }
        val vm = ActivityViewModel(log)
        advanceUntilIdle()
        assertThat(vm.state.value.loading).isFalse()
        assertThat(vm.state.value.error).isNotNull()
    }

    @Test fun `activity notes when the newest rows hide older matches`() = runTest(dispatcher) {
        val rows = (1..600L).map { ToolCallAudit(it, "vibrate", "primary", null, true, null, 1) }.reversed()
        val vm = ActivityViewModel(FakeActivityLog(rows))
        advanceUntilIdle()
        assertThat(vm.state.value.items).hasSize(500)
        assertThat(vm.state.value.capped).isTrue()

        val exactly = ActivityViewModel(FakeActivityLog(rows.take(500)))
        advanceUntilIdle()
        assertThat(exactly.state.value.items).hasSize(500)
        assertThat(exactly.state.value.capped).isFalse()
    }

    @Test fun `a late settings emission doesn't undo a forget or an always`() = runTest(dispatcher) {
        val fake = FakeSettingsStore(AppSettings(alwaysAllowedTools = setOf("send_message")))
        // Writes that haven't landed yet: only older emissions reach the policy.
        val slowWrites = object : SettingsStore by fake {
            override suspend fun update(transform: (AppSettings) -> AppSettings) = awaitCancellation()
        }
        val policy = ApprovalPolicy(slowWrites, this)
        advanceUntilIdle()
        assertThat(policy.isPreApproved("send_message")).isTrue()

        policy.forgetAlways("send_message")
        policy.remember("vibrate", ApprovalScope.Always)
        fake.state.update { it.copy(port = 9000) } // unrelated change, still the old approvals
        advanceUntilIdle()
        assertThat(policy.isPreApproved("send_message")).isFalse()
        assertThat(policy.isPreApproved("vibrate")).isTrue()
        coroutineContext.cancelChildren()
    }

    @Test fun `a computer with its own approval level isn't covered by remembered approvals`() = runTest(dispatcher) {
        val store = FakeSettingsStore()
        val policy = ApprovalPolicy(store, this)
        advanceUntilIdle()
        policy.remember("send_message", ApprovalScope.OneHour)
        val center = ConfirmationCenter(ContextWrapper(null), isAppInForeground = { true }, policy = policy)
        center.hasOwnApprovals = { it == "Kiosk" }
        fun request(label: String) = ToolCallRequest("send_message", mapOf("to" to "Mom"), ToolAnnotations(), label)
        assertThat(center.confirm(request("Laptop"))).isTrue()
        val kiosk = async { center.confirm(request("Kiosk")) }
        runCurrent()
        val asked = center.pending.value.single()
        assertThat(asked.canRemember).isFalse()
        // Even if an "Always" got through, nothing is remembered for it.
        center.answer(asked.id, allow = true, scope = ApprovalScope.Always)
        assertThat(kiosk.await()).isTrue()
        advanceUntilIdle()
        assertThat(policy.isPreApproved("send_message")).isTrue()
        assertThat(store.state.value.alwaysAllowedTools).isEmpty()
        coroutineContext.cancelChildren()
    }

    @Test fun `a phone call is asked about every time`() = runTest(dispatcher) {
        // Also when a restored backup or an older version says "always".
        val store = FakeSettingsStore(AppSettings(alwaysAllowedTools = setOf("make_call")))
        val policy = ApprovalPolicy(store, this)
        advanceUntilIdle()
        assertThat(policy.isPreApproved("make_call")).isFalse()
        assertThat(store.state.value.alwaysAllowedTools).isEmpty()
        val center = ConfirmationCenter(ContextWrapper(null), isAppInForeground = { true }, policy = policy)
        repeat(2) {
            val call = async { center.confirm(ToolCallRequest("make_call", mapOf("number" to "5550100"), ToolAnnotations(), "Laptop")) }
            runCurrent()
            val asked = center.pending.value.single()
            assertThat(asked.canRemember).isFalse()
            center.answer(asked.id, allow = true, scope = ApprovalScope.OneHour)
            assertThat(call.await()).isTrue()
        }
        policy.remember("make_call", ApprovalScope.OneHour)
        assertThat(policy.temporary.value).isEmpty()
        coroutineContext.cancelChildren()
    }

    @Test fun `an allowed tap doesn't run while another approval waits`() = runTest(dispatcher) {
        val center = ConfirmationCenter(ContextWrapper(null), isAppInForeground = { true })
        fun ask(tool: String) = async { runCatching { center.confirm(ToolCallRequest(tool, emptyMap(), ToolAnnotations(), "Laptop")) } }
        val tap = ask("tap")
        runCurrent()
        val send = ask("send_message")
        runCurrent()
        val (first, second) = center.pending.value
        center.answer(first.id, allow = true)
        assertThat(tap.await().exceptionOrNull()?.message).isEqualTo(ConfirmationCenter.BLOCKED_WHILE_PENDING)
        center.answer(second.id, allow = true)
        assertThat(send.await().getOrNull()).isTrue()
        coroutineContext.cancelChildren()
    }

    @Test fun `no tap while a screen asks the user something`() = runTest(dispatcher) {
        val center = ConfirmationCenter(ContextWrapper(null), isAppInForeground = { true })
        val answer = CompletableDeferred<Boolean>()
        val question = async { center.whileAsking { answer.await() } }
        runCurrent()
        val tap = runCatching { center.confirm(ToolCallRequest("tap", emptyMap(), ToolAnnotations(), "Laptop")) }
        assertThat(tap.exceptionOrNull()?.message).isEqualTo(ConfirmationCenter.BLOCKED_WHILE_PENDING)
        answer.complete(true)
        assertThat(question.await()).isTrue()
        assertThat(center.hasPending()).isFalse()
        assertThat(center.isAsking()).isFalse()
    }

    @Test fun `no tap while a client's question waits`() = runTest(dispatcher) {
        var asked = true
        val center = ConfirmationCenter(ContextWrapper(null), isAppInForeground = { true }, clientQuestion = { asked })
        suspend fun tap() = runCatching { center.confirm(ToolCallRequest("reply_to_notification", emptyMap(), ToolAnnotations(), "Laptop")) }
        assertThat(tap().exceptionOrNull()?.message).isEqualTo(ConfirmationCenter.BLOCKED_WHILE_PENDING)
        // The Share screen doesn't show it, so it mustn't block touches there.
        assertThat(center.isAsking()).isFalse()
        asked = false
        val allowed = async { tap() }
        runCurrent()
        center.answer(center.pending.value.single().id, allow = true)
        assertThat(allowed.await().getOrNull()).isTrue()
    }

    @Test fun `approval policy remembers and forgets`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        var clock = 1_000L
        val policy = ApprovalPolicy(settings, this, now = { clock })
        advanceUntilIdle()
        assertThat(policy.isPreApproved("vibrate")).isFalse()
        policy.remember("vibrate", ApprovalScope.OneHour)
        assertThat(policy.isPreApproved("vibrate")).isTrue()
        clock += ApprovalPolicy.ONE_HOUR_MS + 1
        assertThat(policy.isPreApproved("vibrate")).isFalse()
        policy.remember("send_message", ApprovalScope.Always)
        advanceUntilIdle()
        assertThat(settings.state.value.alwaysAllowedTools).containsExactly("send_message")
        assertThat(policy.isPreApproved("send_message")).isTrue()
        policy.forgetAlways("send_message")
        advanceUntilIdle()
        assertThat(policy.isPreApproved("send_message")).isFalse()
        coroutineContext.cancelChildren()
    }

    @Test fun `one 1-hour approval can be withdrawn on its own`() = runTest(dispatcher) {
        var clock = 1_000L
        val policy = ApprovalPolicy(FakeSettingsStore(), this, now = { clock })
        advanceUntilIdle()
        policy.remember("vibrate", ApprovalScope.OneHour)
        policy.remember("tap", ApprovalScope.OneHour)
        policy.forgetTemporary("tap")
        assertThat(policy.isPreApproved("tap")).isFalse()
        assertThat(policy.isPreApproved("vibrate")).isTrue()
        clock += ApprovalPolicy.ONE_HOUR_MS + 1
        assertThat(activeApprovals(policy.temporary.value, clock)).isEmpty()
        coroutineContext.cancelChildren()
    }

    @Test fun `screen control can't be allowed always`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val policy = ApprovalPolicy(settings, this)
        advanceUntilIdle()
        policy.remember("tap", ApprovalScope.Always)
        advanceUntilIdle()
        assertThat(settings.state.value.alwaysAllowedTools).doesNotContain("tap")
        assertThat(policy.isPreApproved("tap")).isFalse()
        // An hour is still possible, with the warning in the dialog.
        policy.remember("tap", ApprovalScope.OneHour)
        assertThat(policy.isPreApproved("tap")).isTrue()
        coroutineContext.cancelChildren()
    }

    @Test fun `screen control saved by an older version is ignored and removed`() = runTest(dispatcher) {
        val settings = FakeSettingsStore(AppSettings(alwaysAllowedTools = setOf("type_text", "vibrate")))
        val policy = ApprovalPolicy(settings, this)
        advanceUntilIdle()
        assertThat(policy.isPreApproved("type_text")).isFalse()
        assertThat(policy.isPreApproved("vibrate")).isTrue()
        assertThat(settings.state.value.alwaysAllowedTools).containsExactly("vibrate")
        coroutineContext.cancelChildren()
    }

    @Test fun `trusting a network while turning the rule on`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val vm = SettingsViewModel(
            settings, FakeServer(), "1.0",
            network = MutableStateFlow(LocalNetwork("192.168.1.2", onWifi = true, ssid = "Home")),
        )
        advanceUntilIdle()
        vm.onIntent(SettingsIntent.SetTrustedWifiOnly(true))
        advanceUntilIdle()
        assertThat(settings.state.value.trustedWifiOnly).isTrue()
        assertThat(settings.state.value.trustedNetworks).containsExactly("Home")
    }

    @Test fun `turning the rule on with the Wi-Fi name hidden asks for access, then trusts the network`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val network = MutableStateFlow(LocalNetwork("192.168.1.2", onWifi = true, ssid = null))
        val vm = SettingsViewModel(settings, FakeServer(), "1.0", network = network)
        advanceUntilIdle()
        val effect = async { vm.effects.first() }
        vm.onIntent(SettingsIntent.SetTrustedWifiOnly(true))
        advanceUntilIdle()
        assertThat((effect.await() as SettingsEffect.LaunchGrant).capability.id).isEqualTo("wifi")
        assertThat(settings.state.value.trustedNetworks).isEmpty()
        network.value = LocalNetwork("192.168.1.2", onWifi = true, ssid = "Home")  // access granted
        advanceUntilIdle()
        assertThat(settings.state.value.trustedNetworks).containsExactly("Home")
        network.value = LocalNetwork("10.0.0.5", onWifi = true, ssid = "Cafe")      // later networks aren't
        advanceUntilIdle()
        assertThat(settings.state.value.trustedNetworks).containsExactly("Home")
    }

    @Test fun `computers are added and revoked through pairing`() = runTest(dispatcher) {
        val settings = FakeSettingsStore()
        val pairing = object : PairingControl {
            override val browserPairing = BrowserPairing()
            override fun openBrowserPairing() = browserPairing.open()
            override suspend fun addComputer(name: String): PairedComputer {
                val c = PairedComputer(name, "token-for-$name-0123456789", 1)
                settings.update { it.copy(pairedComputers = it.pairedComputers + c) }
                return c
            }
            override suspend fun revokeComputer(name: String) {
                settings.update { s -> s.copy(pairedComputers = s.pairedComputers.filterNot { it.name == name }) }
            }
            override suspend fun replaceToken(name: String): PairedComputer? {
                val fresh = PairedComputer(name, "fresh-token-for-$name-0123456789", 1)
                settings.update { s -> s.copy(pairedComputers = s.pairedComputers.map { if (it.name == name) fresh else it }) }
                return fresh
            }
            override suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>) = Unit
            override suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel) = Unit
        }
        val lastUsed = MutableStateFlow<Map<String?, Long>>(emptyMap())
        val vm = ComputersViewModel(pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), lastUsed)
        advanceUntilIdle()
        vm.onIntent(ComputersIntent.AskAdd)
        vm.onIntent(ComputersIntent.EditName("Laptop"))
        vm.onIntent(ComputersIntent.ConfirmAdd)
        advanceUntilIdle()
        assertThat(vm.state.value.computers.map { it.name }).containsExactly("Laptop")
        assertThat(vm.state.value.showingConnection?.claudeCodeCommand()).contains("token-for-Laptop")
        lastUsed.value = mapOf("Laptop" to 42L, "primary" to 99L)
        advanceUntilIdle()
        assertThat(vm.state.value.computers.single().lastUsed).isEqualTo(42L)

        vm.onIntent(ComputersIntent.AskReplaceToken("Laptop"))
        vm.onIntent(ComputersIntent.ConfirmReplaceToken)
        advanceUntilIdle()
        assertThat(vm.state.value.showingConnection?.claudeCodeCommand()).contains("fresh-token-for-Laptop")
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.Message("New token for Laptop. The old one no longer works"))

        vm.onIntent(ComputersIntent.OpenActivity("Laptop"))
        assertThat(vm.state.value.showing).isNull()
        assertThat(vm.effects.first()).isEqualTo(ComputersEffect.OpenActivity("Laptop"))

        vm.onIntent(ComputersIntent.AskRevoke("Laptop"))
        vm.onIntent(ComputersIntent.ConfirmRevoke)
        advanceUntilIdle()
        assertThat(vm.state.value.computers).isEmpty()
    }

    @Test fun `computer commands use the running server's port, not unsaved settings`() = runTest(dispatcher) {
        // HTTPS switched on in Settings, but the running server still serves plain HTTP on 8080.
        val settings = FakeSettingsStore(AppSettings(tlsEnabled = true, pairedComputers = listOf(PairedComputer("Laptop", "t".repeat(32), 1))))
        val status = MutableStateFlow<ServerStatus>(ServerStatus.Running(port = 8080, tls = false, token = "x", toolCount = 1, startedAt = 0))
        val pairing = object : PairingControl {
            override val browserPairing = BrowserPairing()
            override fun openBrowserPairing() = browserPairing.open()
            override suspend fun addComputer(name: String) = error("unused")
            override suspend fun revokeComputer(name: String) = Unit
            override suspend fun replaceToken(name: String) = error("unused")
            override suspend fun setComputerAccess(name: String, access: AccessLevel, tools: Set<String>) = Unit
            override suspend fun setComputerApprovals(name: String, approvals: ApprovalLevel) = Unit
        }
        val vm = ComputersViewModel(pairing, settings, MutableStateFlow(LocalNetwork("10.0.0.2", onWifi = true)), MutableStateFlow(emptyMap()), status)
        advanceUntilIdle()
        vm.onIntent(ComputersIntent.Show("Laptop"))
        advanceUntilIdle()
        assertThat(vm.state.value.showingConnection?.claudeCodeCommand()).contains("http://10.0.0.2:8080/mcp")
        // Once stopped, the next start uses the saved settings.
        status.value = ServerStatus.Stopped
        advanceUntilIdle()
        assertThat(vm.state.value.showingConnection?.claudeCodeCommand()).contains("https://10.0.0.2:8443/mcp")
    }

    @Test fun `a new version is announced once, and never one the user dismissed`() = runTest(dispatcher) {
        var clock = 10L * 24 * 60 * 60 * 1000
        var tag = "v0.19.0"
        val told = mutableListOf<String>()
        val settings = FakeSettingsStore(AppSettings(checkForUpdates = true))
        val checker = UpdateChecker(settings, "0.18.0", fetchLatestTag = { tag }, now = { clock }, notify = { told += it })
        checker.checkIfDue()
        assertThat(told).containsExactly("0.19.0")
        clock += 25 * 60 * 60 * 1000
        checker.checkIfDue()
        assertThat(told).containsExactly("0.19.0")
        // "Check now" in Settings shows its own answer, so it doesn't notify.
        tag = "v0.19.1"
        assertThat(checker.checkNow()).isEqualTo("0.19.1")
        assertThat(told).containsExactly("0.19.0")
        settings.update { it.copy(dismissedUpdate = "0.19.1") }
        clock += 25 * 60 * 60 * 1000
        checker.checkIfDue()
        assertThat(told).containsExactly("0.19.0")
        // Up to date: nothing.
        val current = UpdateChecker(FakeSettingsStore(AppSettings(checkForUpdates = true)), "0.19.1", fetchLatestTag = { "v0.19.1" }, now = { clock }, notify = { told += it })
        current.checkIfDue()
        assertThat(told).containsExactly("0.19.0")
    }

    @Test fun `a failed update check waits an hour instead of every app open`() = runTest(dispatcher) {
        var clock = 10L * 24 * 60 * 60 * 1000
        var calls = 0
        val settings = FakeSettingsStore(AppSettings(checkForUpdates = true))
        val checker = UpdateChecker(settings, "0.13.0", fetchLatestTag = { calls++; null }, now = { clock })
        checker.checkIfDue()
        checker.checkIfDue()
        assertThat(calls).isEqualTo(1)
        clock += 61 * 60 * 1000
        checker.checkIfDue()
        assertThat(calls).isEqualTo(2)
    }
}
