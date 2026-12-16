package io.droidmcp.app.feature.settings

import androidx.compose.foundation.layout.height
import androidx.compose.material3.Checkbox
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.droidmcp.app.data.backup.SettingsBackup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import io.droidmcp.app.data.server.localHost
import io.droidmcp.app.data.server.LocalNameState
import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.BrightnessAuto
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import io.droidmcp.app.confirm.activeApprovals
import kotlinx.coroutines.delay
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.net.toUri
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.R
import io.droidmcp.app.data.settings.ThemeMode
import io.droidmcp.app.ui.components.APPLYING_TEXT
import io.droidmcp.app.ui.components.Banner
import io.droidmcp.app.ui.components.BannerTone
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.components.SectionHeader
import io.droidmcp.app.ui.components.RowDivider
import io.droidmcp.app.ui.components.SettingsGroup
import io.droidmcp.app.ui.components.SwitchRow
import io.droidmcp.app.ui.grant.rememberGrantLauncher
import io.droidmcp.app.ui.grant.startSafely
import io.droidmcp.app.ui.components.FingerprintRow
import io.droidmcp.app.ui.copyText
import io.droidmcp.app.ui.theme.AppTheme

@Composable
fun SettingsRoute(
    viewModel: SettingsViewModel,
    onBack: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenComputers: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    // MainActivity re-checks permissions on resume, which also covers coming back from the dialog.
    val grant = rememberGrantLauncher(onReturn = {})
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(SettingsBackup.MIME_TYPE)) { uri ->
        viewModel.onIntent(SettingsIntent.BackupDestinationChosen(uri?.toString()))
    }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        viewModel.onIntent(SettingsIntent.BackupSourceChosen(uri?.toString()))
    }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                SettingsEffect.NavigatePermissions -> onOpenPermissions()
                is SettingsEffect.LaunchGrant -> grant(effect.capability)
                SettingsEffect.NavigateComputers -> onOpenComputers()
                is SettingsEffect.OpenUrl -> context.startSafely(Intent(Intent.ACTION_VIEW, effect.url.toUri()))
                is SettingsEffect.Message -> snackbar.showSnackbar(effect.text)
                is SettingsEffect.Copy -> if (context.copyText(effect.what, effect.text, sensitive = false)) {
                    snackbar.showSnackbar("${effect.what} copied")
                }
                is SettingsEffect.PickBackupDestination -> context.launchSafely { saveBackup.launch(effect.fileName) }
                SettingsEffect.PickBackupSource -> context.launchSafely { openBackup.launch(arrayOf("*/*")) }
            }
        }
    }

    ScreenScaffold(
        title = "Settings",
        snackbarHostState = snackbar,
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back") }
        },
    ) { padding ->
        SettingsContent(state, viewModel::onIntent, padding)
    }

    if (state.confirmRotate) {
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(SettingsIntent.CancelRotateToken) },
            title = { Text("Create a new token?") },
            text = { Text("Every connected client stops working until you copy the new command to it. Use this if the token leaked.") },
            confirmButton = { TextButton(onClick = { viewModel.onIntent(SettingsIntent.ConfirmRotateToken) }) { Text("Create") } },
            dismissButton = { TextButton(onClick = { viewModel.onIntent(SettingsIntent.CancelRotateToken) }) { Text("Cancel") } },
        )
    }
    if (state.showLicenses) {
        LicensesDialog(onDismiss = { viewModel.onIntent(SettingsIntent.HideLicenses) })
    }
    state.backup?.let { BackupDialogs(it, viewModel::onIntent) }
}

@Composable
fun SettingsContent(state: SettingsState, onIntent: (SettingsIntent) -> Unit, contentPadding: PaddingValues) {
    LazyColumn(
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = contentPadding.calculateTopPadding(), bottom = 32.dp),
    ) {
        item(key = "restart") {
            AnimatedVisibility(state.restartNeeded, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Banner(
                    text = APPLYING_TEXT,
                    icon = Icons.Outlined.Restore,
                    tone = BannerTone.Info,
                )
            }
        }

        item(key = "appearance-header") { SectionHeader("Appearance") }
        item(key = "appearance") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text("Theme", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "System follows your phone's dark theme setting.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    SingleChoiceSegmentedButtonRow(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                    ) {
                        ThemeMode.entries.forEachIndexed { index, mode ->
                            SegmentedButton(
                                selected = state.themeMode == mode,
                                onClick = { onIntent(SettingsIntent.SetThemeMode(mode)) },
                                shape = SegmentedButtonDefaults.itemShape(index, ThemeMode.entries.size),
                                icon = {
                                    Icon(
                                        when (mode) {
                                            ThemeMode.System -> Icons.Outlined.BrightnessAuto
                                            ThemeMode.Light -> Icons.Outlined.LightMode
                                            ThemeMode.Dark -> Icons.Outlined.DarkMode
                                        },
                                        contentDescription = null,
                                        modifier = Modifier.size(SegmentedButtonDefaults.IconSize),
                                    )
                                },
                            ) { Text(mode.name) }
                        }
                    }
                }
            }
        }

        item(key = "access-header") { SectionHeader("Access") }
        item(key = "access") {
            SettingsGroup {
                NavRow("Permissions", "What clients are allowed to use on this phone", onClick = { onIntent(SettingsIntent.OpenPermissions) })
                RowDivider()
                NavRow(
                    "Computers",
                    when (state.computerCount) {
                        0 -> "Give each computer its own token"
                        1 -> "1 computer with its own token"
                        else -> "${state.computerCount} computers with their own tokens"
                    },
                    onClick = { onIntent(SettingsIntent.OpenComputers) },
                )
                RowDivider()
                NavRow("Create a new token", "Disconnects every client using the shared token", onClick = { onIntent(SettingsIntent.AskRotateToken) })
            }
        }

        item(key = "approvals-header") { SectionHeader("Approvals", subtitle = "Tools that run without asking you first") }
        item(key = "approvals") {
            // Re-read the clock every 30 s, so expired 1-hour approvals drop off and "min left" stays
            // true, and at once when approvals change (one granted while this screen is open).
            val now by produceState(System.currentTimeMillis(), state.temporarilyAllowed) {
                value = System.currentTimeMillis()
                while (true) {
                    delay(30_000)
                    value = System.currentTimeMillis()
                }
            }
            val temporary = activeApprovals(state.temporarilyAllowed, now)
            SettingsGroup {
                if (state.alwaysAllowed.isEmpty() && temporary.isEmpty()) {
                    Text(
                        "Nothing yet. When you tap \"Always allow\" on an approval, the tool shows up here.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                state.alwaysAllowed.forEachIndexed { index, tool ->
                    if (index > 0) RowDivider()
                    RemovableRow(
                        title = tool,
                        subtitle = "Always allowed",
                        mono = true,
                        removeLabel = "Ask again for $tool",
                        onRemove = { onIntent(SettingsIntent.ForgetAlwaysAllowed(tool)) },
                    )
                }
                temporary.forEachIndexed { index, (tool, until) ->
                    if (index > 0 || state.alwaysAllowed.isNotEmpty()) RowDivider()
                    val minutes = ((until - now + 59_999) / 60_000).coerceAtLeast(1)
                    RemovableRow(
                        title = tool,
                        subtitle = if (minutes == 1L) "Allowed for 1 more minute" else "Allowed for $minutes more minutes",
                        mono = true,
                        removeLabel = "Ask again for $tool",
                        onRemove = { onIntent(SettingsIntent.ForgetTemporaryApproval(tool)) },
                    )
                }
                if (temporary.size > 1) {
                    RowDivider()
                    TextButton(
                        onClick = { onIntent(SettingsIntent.ForgetTemporaryApprovals) },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) { Text("Ask again for all ${temporary.size}") }
                }
            }
        }

        item(key = "server-header") { SectionHeader("Server") }
        item(key = "server") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text("Port", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Clients connect to this port over Wi-Fi.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.Top) {
                        OutlinedTextField(
                            value = state.portInput,
                            onValueChange = { onIntent(SettingsIntent.EditPort(it)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            textStyle = AppTheme.code.medium,
                            isError = state.portError != null,
                            supportingText = state.portError?.let { { Text(it) } },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { onIntent(SettingsIntent.SavePort) }),
                        )
                        Spacer(Modifier.width(8.dp))
                        TextButton(
                            onClick = { onIntent(SettingsIntent.SavePort) },
                            enabled = state.portChanged,
                            modifier = Modifier.padding(top = 4.dp),
                        ) { Text("Save") }
                    }
                }
                RowDivider()
                SwitchRow(
                    title = "HTTPS",
                    subtitle = "Encrypts traffic with the phone's own certificate on port 8443. Each computer trusts it once; Home shows how.",
                    checked = state.tls,
                    onChange = { onIntent(SettingsIntent.SetTls(it)) },
                )
                state.tlsFingerprint?.let { fingerprint ->
                    FingerprintRow(
                        fingerprint,
                        onCopy = { onIntent(SettingsIntent.CopyFingerprint) },
                        modifier = Modifier.padding(start = 16.dp, end = 4.dp, bottom = 8.dp),
                    )
                }
                RowDivider()
                SwitchRow(
                    title = "Start when the phone starts",
                    subtitle = "Turns the server on after a restart, so you never have to open the app.",
                    checked = state.startOnBoot,
                    onChange = { onIntent(SettingsIntent.SetStartOnBoot(it)) },
                )
            }
        }

        item(key = "network-header") { SectionHeader("Network") }
        item(key = "network") {
            SettingsGroup {
                SwitchRow(
                    title = "Reach the phone by name",
                    subtitle = "Computers on the same Wi-Fi can use ${localHost(state.localName)} instead of an address that changes.",
                    checked = state.localNameEnabled,
                    onChange = { onIntent(SettingsIntent.SetLocalNameEnabled(it)) },
                )
                if (state.localNameEnabled) LocalNameEditor(state, onIntent)
                RowDivider()
                SwitchRow(
                    title = "USB only",
                    subtitle = "Listens only for a computer connected by USB with adb forward. Nothing on Wi-Fi can reach the server.",
                    checked = state.usbOnly,
                    onChange = { onIntent(SettingsIntent.SetUsbOnly(it)) },
                )
                RowDivider()
                SwitchRow(
                    title = "Trusted Wi-Fi only",
                    subtitle = "Pauses the server on any other network, like a café or hotel Wi-Fi, and resumes at home.",
                    checked = state.trustedWifiOnly,
                    onChange = { onIntent(SettingsIntent.SetTrustedWifiOnly(it)) },
                )
                if (state.showNetworks) {
                    if (!state.trustedWifiOnly) {
                        RowDivider()
                        Text(
                            "With HTTPS off, traffic isn't encrypted, so the server asks before it serves on a Wi-Fi not listed here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    state.trustedNetworks.forEach { ssid ->
                        RowDivider()
                        RemovableRow(
                            title = ssid,
                            subtitle = if (ssid == state.currentSsid) "Trusted · connected now" else "Trusted",
                            removeLabel = "Stop trusting $ssid",
                            onRemove = { onIntent(SettingsIntent.ForgetNetwork(ssid)) },
                        )
                    }
                    state.unnamedNetworks.forEach { fingerprint ->
                        RowDivider()
                        RemovableRow(
                            title = describeFingerprint(fingerprint),
                            subtitle = "Trusted · no name (wired, or hidden at the time)",
                            removeLabel = "Stop trusting this network",
                            onRemove = { onIntent(SettingsIntent.ForgetUnnamedNetwork(fingerprint)) },
                        )
                    }
                    val ssid = state.currentSsid
                    when {
                        ssid != null && !state.currentNetworkTrusted -> {
                            RowDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(ssid, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "Connected now · not trusted",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { onIntent(SettingsIntent.TrustCurrentNetwork) }) { Text("Trust") }
                            }
                        }
                        ssid == null && state.onWifi -> {
                            RowDivider()
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "Android hides the Wi-Fi name until droid-mcp has Wi-Fi details access and Location is on.",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { onIntent(SettingsIntent.AllowWifiDetails) }) { Text("Allow") }
                            }
                        }
                    }
                }
            }
        }

        item(key = "shell-header") { SectionHeader("Shell tools") }
        item(key = "shell") {
            SettingsGroup {
                SwitchRow(
                    title = "Safe shell policy",
                    subtitle = "Shizuku and root tools refuse sensitive settings and powerful permission grants. Turn off only if you know why.",
                    checked = state.strictShellPolicy,
                    onChange = { onIntent(SettingsIntent.SetStrictShellPolicy(it)) },
                )
            }
        }

        item(key = "backup-header") { SectionHeader("Backup", subtitle = "For moving to a new phone") }
        item(key = "backup") {
            SettingsGroup {
                NavRow(
                    title = "Save settings to a file",
                    subtitle = "Protected by a password you choose",
                    onClick = { onIntent(SettingsIntent.StartExport) },
                )
                RowDivider()
                NavRow(
                    title = "Restore from a file",
                    subtitle = "Replaces the settings on this phone",
                    onClick = { onIntent(SettingsIntent.StartImport) },
                )
            }
        }

        item(key = "about-header") { SectionHeader("About") }
        item(key = "about") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text("droid-mcp", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Version ${state.versionName} · Apache 2.0",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RowDivider()
                SwitchRow(
                    title = "Check for updates",
                    subtitle = "Once a day, asks GitHub whether a newer version is out. Nothing else is sent.",
                    checked = state.checkForUpdates,
                    onChange = { onIntent(SettingsIntent.SetCheckForUpdates(it)) },
                )
                RowDivider()
                NavRow(
                    "Check now",
                    if (state.checkingForUpdates) "Checking\u2026" else null,
                    onClick = { onIntent(SettingsIntent.CheckForUpdatesNow) },
                )
                RowDivider()
                NavRow("Source code", "github.com/stixez/droid-mcp", external = true, onClick = { onIntent(SettingsIntent.OpenSource) })
                RowDivider()
                NavRow("Open source licences", null, onClick = { onIntent(SettingsIntent.ShowLicenses) })
            }
        }
    }
}

@Composable
private fun NavRow(title: String, subtitle: String?, external: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(
            if (external) Icons.AutoMirrored.Outlined.OpenInNew else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}



@Composable
private fun LicensesDialog(onDismiss: () -> Unit) {
    val resources = LocalResources.current
    val ofl = remember(resources) {
        resources.openRawResource(R.raw.jetbrains_mono_ofl).bufferedReader().use { it.readText() }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Open source licences") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "droid-mcp is Apache 2.0. It builds on Kotlin, Jetpack Compose and AndroidX, Ktor and Netty (Apache 2.0), " +
                        "BouncyCastle (MIT), Shizuku (Apache 2.0), libsu (Apache 2.0), ZXing (Apache 2.0) and Google ML Kit " +
                        "(ML Kit terms).",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.padding(top = 12.dp))
                Text(stringResource(R.string.app_name) + " uses JetBrains Mono:", style = MaterialTheme.typography.titleSmall)
                Text(ofl, style = AppTheme.code.small, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

/** A list row with a remove button, for trusted networks and remembered approvals. */
@Composable
private fun RemovableRow(title: String, subtitle: String, removeLabel: String, onRemove: () -> Unit, mono: Boolean = false) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = if (mono) AppTheme.code.label else MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = onRemove) { Icon(Icons.Outlined.Close, contentDescription = removeLabel) }
    }
}


@Composable
private fun LocalNameEditor(state: SettingsState, onIntent: (SettingsIntent) -> Unit) {
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            OutlinedTextField(
                value = state.localNameInput,
                onValueChange = { onIntent(SettingsIntent.EditLocalName(it)) },
                modifier = Modifier.weight(1f),
                singleLine = true,
                textStyle = AppTheme.code.medium,
                suffix = { Text(".local", style = AppTheme.code.medium) },
                isError = state.localNameError != null,
                supportingText = state.localNameError?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onIntent(SettingsIntent.SaveLocalName) }),
            )
            Spacer(Modifier.width(8.dp))
            TextButton(
                onClick = { onIntent(SettingsIntent.SaveLocalName) },
                enabled = state.localNameChanged,
                modifier = Modifier.padding(top = 4.dp),
            ) { Text("Save") }
        }
        localNameStatusText(state)?.let { (text, problem) ->
            Text(
                text,
                style = MaterialTheme.typography.bodySmall,
                color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
    }
}

/** Pure: a line about the responder for the saved name, and whether it's a problem; null to say nothing. */
internal fun localNameStatusText(state: SettingsState): Pair<String, Boolean>? = when (val s = state.localNameStatus) {
    is LocalNameState.Active -> "Answering as ${localHost(s.name)}" to false
    is LocalNameState.Checking -> "Checking that ${localHost(s.name)} is free…" to false
    is LocalNameState.InUse -> "Another device on this Wi-Fi is already ${localHost(s.name)}. Pick another name." to true
    is LocalNameState.Failed -> "Couldn't answer as ${localHost(s.name)}: ${s.reason}" to true
    LocalNameState.Off -> (if (state.usbOnly) "Not used while USB only is on" else "Starts with the server, on Wi-Fi") to false
}

/** A picker that's missing (no Files app, or a locked-down profile) shouldn't crash the screen. */
private fun android.content.Context.launchSafely(launch: () -> Unit) {
    try {
        launch()
    } catch (_: android.content.ActivityNotFoundException) {
        android.widget.Toast.makeText(this, "No app on this phone can pick files", android.widget.Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun BackupDialogs(dialog: BackupDialog, onIntent: (SettingsIntent) -> Unit) {
    val cancel = { onIntent(SettingsIntent.CancelBackup) }
    when (dialog) {
        is BackupDialog.Export -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text("Save settings") },
            text = {
                Column {
                    Text(
                        "Choose a password for the file. You'll need it to restore; nobody can open the file without it.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    PasswordField(dialog.password, "Password", enabled = !dialog.working) { onIntent(SettingsIntent.EditBackupPassword(it)) }
                    Spacer(Modifier.height(8.dp))
                    PasswordField(dialog.confirm, "Password again", enabled = !dialog.working, error = dialog.error) {
                        onIntent(SettingsIntent.EditBackupConfirm(it))
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .toggleable(
                                value = dialog.withSecrets,
                                enabled = !dialog.working,
                                role = Role.Checkbox,
                                onValueChange = { onIntent(SettingsIntent.SetBackupSecrets(it)) },
                            )
                            .padding(top = 12.dp),
                        verticalAlignment = Alignment.Top,
                    ) {
                        Checkbox(checked = dialog.withSecrets, onCheckedChange = null)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text("Include tokens and the HTTPS certificate", style = MaterialTheme.typography.bodyLarge)
                            Text(
                                "Your computers then connect to the new phone without pairing again. Anyone with the " +
                                    "file and the password could connect too.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmExport) }, enabled = !dialog.working) {
                    Text(if (dialog.working) "Saving…" else "Choose where to save")
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text("Cancel") } },
        )
        is BackupDialog.Unlock -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text("Open backup") },
            text = {
                Column {
                    Text("Enter the password the backup was saved with.", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    PasswordField(dialog.password, "Password", enabled = !dialog.working, error = dialog.error) {
                        onIntent(SettingsIntent.EditBackupPassword(it))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmUnlock) }, enabled = !dialog.working && dialog.password.isNotEmpty()) {
                    Text(if (dialog.working) "Opening…" else "Open")
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text("Cancel") } },
        )
        is BackupDialog.ConfirmRestore -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text("Restore these settings?") },
            text = { Text(describeRestore(dialog.contents)) },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmRestore) }, enabled = !dialog.working) {
                    Text(if (dialog.working) "Restoring…" else "Restore")
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text("Cancel") } },
        )
    }
}

@Composable
private fun PasswordField(value: String, label: String, enabled: Boolean, error: String? = null, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}
