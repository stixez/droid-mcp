package io.droidmcp.app.feature.settings

import android.provider.Settings as AndroidSettings
import androidx.compose.ui.platform.LocalConfiguration
import android.os.Build
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Checkbox
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.droidmcp.app.data.backup.SettingsBackup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import io.droidmcp.app.data.server.isTailscaleAddress
import io.droidmcp.app.data.server.WEEK
import io.droidmcp.app.data.server.formatMinutes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import android.text.format.DateFormat
import java.time.format.TextStyle
import java.util.Locale
import io.droidmcp.app.data.server.localNameSupported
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
import androidx.compose.ui.res.pluralStringResource
import io.droidmcp.app.ui.text.Strings
import android.content.ActivityNotFoundException
import android.content.Context
import android.widget.Toast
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
                    snackbar.showSnackbar(Strings.get(R.string.common_copied, effect.what))
                }
                is SettingsEffect.PickBackupDestination -> context.launchSafely { saveBackup.launch(effect.fileName) }
                SettingsEffect.PickBackupSource -> context.launchSafely { openBackup.launch(arrayOf("*/*")) }
            }
        }
    }

    ScreenScaffold(
        title = stringResource(R.string.common_settings),
        snackbarHostState = snackbar,
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
        },
    ) { padding ->
        SettingsContent(state, viewModel::onIntent, padding)
    }

    if (state.confirmRotate) {
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(SettingsIntent.CancelRotateToken) },
            title = { Text(stringResource(R.string.settings_rotate_title)) },
            text = { Text(stringResource(R.string.settings_rotate_text)) },
            confirmButton = { TextButton(onClick = { viewModel.onIntent(SettingsIntent.ConfirmRotateToken) }) { Text(stringResource(R.string.settings_rotate_confirm)) } },
            dismissButton = { TextButton(onClick = { viewModel.onIntent(SettingsIntent.CancelRotateToken) }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (state.showLicenses) {
        LicensesDialog(onDismiss = { viewModel.onIntent(SettingsIntent.HideLicenses) })
    }
    state.backup?.let { BackupDialogs(it, viewModel::onIntent) }
    state.editingTime?.let { end ->
        TimeDialog(if (end == HoursEnd.From) state.activeFrom else state.activeUntil, viewModel::onIntent)
    }
    if (state.choosingIdleStop) IdleStopDialog(state.idleStopMinutes, viewModel::onIntent)
}

/** "Never", or how long without a call before the server stops. */
internal fun idleStopLabel(minutes: Int): String = when {
    minutes <= 0 -> Strings.get(R.string.settings_idle_stop_never)
    minutes % 60 == 0 -> Strings.plural(R.plurals.settings_idle_stop_hours, minutes / 60, minutes / 60)
    else -> Strings.plural(R.plurals.settings_idle_stop_minutes, minutes, minutes)
}

@Composable
private fun ActiveHoursEditor(state: SettingsState, onIntent: (SettingsIntent) -> Unit) {
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()
    Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onIntent(SettingsIntent.EditTime(HoursEnd.From)) }) {
                Text(stringResource(R.string.settings_active_from, formatMinutes(state.activeFrom, locale)))
            }
            TextButton(onClick = { onIntent(SettingsIntent.EditTime(HoursEnd.Until)) }) {
                Text(stringResource(R.string.settings_active_until, formatMinutes(state.activeUntil, locale)))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            WEEK.forEach { day ->
                FilterChip(
                    selected = day.value in state.activeDays,
                    onClick = { onIntent(SettingsIntent.ToggleDay(day.value)) },
                    label = { Text(day.getDisplayName(TextStyle.SHORT, locale)) },
                )
            }
        }
        Text(
            activeHoursSummary(state),
            style = MaterialTheme.typography.bodySmall,
            color = if (state.activeDays.isEmpty()) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** Under the editor: what the hours mean, past midnight and the empty week included. */
internal fun activeHoursSummary(state: SettingsState): String = when {
    state.activeDays.isEmpty() -> Strings.get(R.string.settings_active_no_days)
    state.activeFrom == state.activeUntil -> Strings.get(R.string.settings_active_all_day)
    state.activeUntil < state.activeFrom -> Strings.get(R.string.settings_active_overnight)
    else -> Strings.get(R.string.settings_active_outside)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(minutes: Int, onIntent: (SettingsIntent) -> Unit) {
    val context = LocalContext.current
    val picker = rememberTimePickerState(minutes / 60, minutes % 60, DateFormat.is24HourFormat(context))
    AlertDialog(
        onDismissRequest = { onIntent(SettingsIntent.CancelTime) },
        text = { TimePicker(picker) },
        confirmButton = {
            TextButton(onClick = { onIntent(SettingsIntent.SetTime(picker.hour * 60 + picker.minute)) }) { Text(stringResource(R.string.common_save)) }
        },
        dismissButton = { TextButton(onClick = { onIntent(SettingsIntent.CancelTime) }) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun IdleStopDialog(current: Int, onIntent: (SettingsIntent) -> Unit) {
    AlertDialog(
        onDismissRequest = { onIntent(SettingsIntent.CancelIdleStop) },
        title = { Text(stringResource(R.string.settings_idle_stop)) },
        text = {
            Column(Modifier.selectableGroup()) {
                Text(
                    stringResource(R.string.settings_idle_stop_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
                IDLE_STOP_CHOICES.forEach { minutes ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .selectable(selected = minutes == current, onClick = { onIntent(SettingsIntent.SetIdleStop(minutes)) }, role = Role.RadioButton)
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = minutes == current, onClick = null)
                        Spacer(Modifier.width(16.dp))
                        Text(idleStopLabel(minutes), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { onIntent(SettingsIntent.CancelIdleStop) }) { Text(stringResource(R.string.common_cancel)) } },
    )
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

        item(key = "appearance-header") { SectionHeader(stringResource(R.string.settings_appearance)) }
        item(key = "appearance") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.settings_theme), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_theme_hint),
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
                            ) {
                                Text(
                                    stringResource(
                                        when (mode) {
                                            ThemeMode.System -> R.string.settings_theme_system
                                            ThemeMode.Light -> R.string.settings_theme_light
                                            ThemeMode.Dark -> R.string.settings_theme_dark
                                        },
                                    ),
                                )
                            }
                        }
                    }
                }
                // Android 13+ has a per-app language page; older versions follow the phone's language.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val context = LocalContext.current
                    val locale = LocalConfiguration.current.locales[0]
                    RowDivider()
                    NavRow(
                        title = stringResource(R.string.settings_language),
                        subtitle = locale.getDisplayName(locale).replaceFirstChar { it.titlecase(locale) },
                        external = true,
                        onClick = {
                            context.startSafely(
                                Intent(AndroidSettings.ACTION_APP_LOCALE_SETTINGS, "package:${context.packageName}".toUri()),
                            )
                        },
                    )
                }
            }
        }

        item(key = "access-header") { SectionHeader(stringResource(R.string.settings_access)) }
        item(key = "access") {
            SettingsGroup {
                NavRow(stringResource(R.string.settings_permissions), stringResource(R.string.settings_permissions_hint), onClick = { onIntent(SettingsIntent.OpenPermissions) })
                RowDivider()
                NavRow(
                    stringResource(R.string.settings_computers),
                    when (state.computerCount) {
                        0 -> stringResource(R.string.settings_computers_none)
                        else -> pluralStringResource(R.plurals.settings_computers_count, state.computerCount, state.computerCount)
                    },
                    onClick = { onIntent(SettingsIntent.OpenComputers) },
                )
                RowDivider()
                NavRow(stringResource(R.string.settings_new_token), stringResource(R.string.settings_new_token_hint), onClick = { onIntent(SettingsIntent.AskRotateToken) })
            }
        }

        item(key = "approvals-header") {
            SectionHeader(stringResource(R.string.settings_approvals), subtitle = stringResource(R.string.settings_approvals_subtitle))
        }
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
                        stringResource(R.string.settings_approvals_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp),
                    )
                }
                state.alwaysAllowed.forEachIndexed { index, tool ->
                    if (index > 0) RowDivider()
                    RemovableRow(
                        title = tool,
                        subtitle = stringResource(R.string.settings_always_allowed),
                        mono = true,
                        removeLabel = stringResource(R.string.settings_ask_again_for, tool),
                        onRemove = { onIntent(SettingsIntent.ForgetAlwaysAllowed(tool)) },
                    )
                }
                temporary.forEachIndexed { index, (tool, until) ->
                    if (index > 0 || state.alwaysAllowed.isNotEmpty()) RowDivider()
                    val minutes = ((until - now + 59_999) / 60_000).coerceAtLeast(1)
                    RemovableRow(
                        title = tool,
                        subtitle = pluralStringResource(R.plurals.settings_allowed_minutes, minutes.toInt(), minutes.toInt()),
                        mono = true,
                        removeLabel = stringResource(R.string.settings_ask_again_for, tool),
                        onRemove = { onIntent(SettingsIntent.ForgetTemporaryApproval(tool)) },
                    )
                }
                if (temporary.size > 1) {
                    RowDivider()
                    TextButton(
                        onClick = { onIntent(SettingsIntent.ForgetTemporaryApprovals) },
                        modifier = Modifier.padding(horizontal = 8.dp),
                    ) { Text(stringResource(R.string.settings_ask_again_all, temporary.size)) }
                }
            }
        }

        item(key = "server-header") { SectionHeader(stringResource(R.string.settings_server)) }
        item(key = "server") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.settings_port), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_port_hint),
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
                        ) { Text(stringResource(R.string.common_save)) }
                    }
                }
                RowDivider()
                SwitchRow(
                    title = "HTTPS",
                    subtitle = stringResource(R.string.settings_https_hint),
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
                    title = stringResource(R.string.settings_start_on_boot),
                    subtitle = stringResource(R.string.settings_start_on_boot_hint),
                    checked = state.startOnBoot,
                    onChange = { onIntent(SettingsIntent.SetStartOnBoot(it)) },
                )
                RowDivider()
                SwitchRow(
                    title = stringResource(R.string.settings_active_hours),
                    subtitle = stringResource(R.string.settings_active_hours_hint),
                    checked = state.activeHoursEnabled,
                    onChange = { onIntent(SettingsIntent.SetActiveHours(it)) },
                )
                if (state.activeHoursEnabled) ActiveHoursEditor(state, onIntent)
                RowDivider()
                NavRow(
                    title = stringResource(R.string.settings_idle_stop),
                    subtitle = idleStopLabel(state.idleStopMinutes),
                    onClick = { onIntent(SettingsIntent.AskIdleStop) },
                )
            }
        }

        item(key = "network-header") { SectionHeader(stringResource(R.string.settings_network)) }
        item(key = "network") {
            SettingsGroup {
                // Not offered before Android 14: see localNameSupported.
                if (localNameSupported) {
                    SwitchRow(
                        title = stringResource(R.string.settings_local_name),
                        subtitle = stringResource(R.string.settings_local_name_hint, localHost(state.localName)),
                        checked = state.localNameEnabled,
                        onChange = { onIntent(SettingsIntent.SetLocalNameEnabled(it)) },
                    )
                    if (state.localNameEnabled) LocalNameEditor(state, onIntent)
                    RowDivider()
                }
                SwitchRow(
                    title = stringResource(R.string.settings_usb_only),
                    subtitle = stringResource(R.string.settings_usb_only_hint),
                    checked = state.usbOnly,
                    onChange = { onIntent(SettingsIntent.SetUsbOnly(it)) },
                )
                // USB only listens on loopback, where no VPN reaches.
                if (!state.usbOnly) {
                    RowDivider()
                    SwitchRow(
                        title = stringResource(R.string.settings_vpn),
                        subtitle = stringResource(R.string.settings_vpn_hint),
                        checked = state.vpnEnabled,
                        onChange = { onIntent(SettingsIntent.SetVpnEnabled(it)) },
                    )
                    if (state.vpnEnabled) {
                        Text(
                            vpnStatusText(state.vpnAddress),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (state.vpnAddress == null) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                        )
                    }
                }
                RowDivider()
                SwitchRow(
                    title = stringResource(R.string.settings_trusted_wifi_only),
                    subtitle = stringResource(R.string.settings_trusted_wifi_only_hint),
                    checked = state.trustedWifiOnly,
                    onChange = { onIntent(SettingsIntent.SetTrustedWifiOnly(it)) },
                )
                if (state.showNetworks) {
                    if (!state.trustedWifiOnly) {
                        RowDivider()
                        Text(
                            stringResource(R.string.settings_networks_unencrypted),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    state.trustedNetworks.forEach { ssid ->
                        RowDivider()
                        RemovableRow(
                            title = ssid,
                            subtitle = stringResource(if (ssid == state.currentSsid) R.string.settings_network_trusted_connected else R.string.settings_network_trusted),
                            removeLabel = stringResource(R.string.settings_network_stop_trusting, ssid),
                            onRemove = { onIntent(SettingsIntent.ForgetNetwork(ssid)) },
                        )
                    }
                    state.unnamedNetworks.forEach { fingerprint ->
                        RowDivider()
                        RemovableRow(
                            title = describeFingerprint(fingerprint),
                            subtitle = stringResource(R.string.settings_network_unnamed),
                            removeLabel = stringResource(R.string.settings_network_stop_trusting_unnamed),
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
                                        stringResource(R.string.settings_network_connected_untrusted),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(onClick = { onIntent(SettingsIntent.TrustCurrentNetwork) }) { Text(stringResource(R.string.settings_network_trust)) }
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
                                    stringResource(R.string.settings_network_name_hidden),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(onClick = { onIntent(SettingsIntent.AllowWifiDetails) }) { Text(stringResource(R.string.settings_network_allow)) }
                            }
                        }
                    }
                }
            }
        }

        item(key = "shell-header") { SectionHeader(stringResource(R.string.settings_shell)) }
        item(key = "shell") {
            SettingsGroup {
                SwitchRow(
                    title = stringResource(R.string.settings_safe_shell),
                    subtitle = stringResource(R.string.settings_safe_shell_hint),
                    checked = state.strictShellPolicy,
                    onChange = { onIntent(SettingsIntent.SetStrictShellPolicy(it)) },
                )
            }
        }

        item(key = "backup-header") {
            SectionHeader(stringResource(R.string.backup_section), subtitle = stringResource(R.string.backup_section_subtitle))
        }
        item(key = "backup") {
            SettingsGroup {
                NavRow(
                    title = stringResource(R.string.backup_save_row),
                    subtitle = stringResource(R.string.backup_save_row_hint),
                    onClick = { onIntent(SettingsIntent.StartExport) },
                )
                RowDivider()
                NavRow(
                    title = stringResource(R.string.backup_restore_row),
                    subtitle = stringResource(R.string.backup_restore_row_hint),
                    onClick = { onIntent(SettingsIntent.StartImport) },
                )
            }
        }

        item(key = "about-header") { SectionHeader(stringResource(R.string.settings_about)) }
        item(key = "about") {
            SettingsGroup {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.settings_version, state.versionName),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                RowDivider()
                SwitchRow(
                    title = stringResource(R.string.update_check),
                    subtitle = stringResource(R.string.update_check_hint),
                    checked = state.checkForUpdates,
                    onChange = { onIntent(SettingsIntent.SetCheckForUpdates(it)) },
                )
                RowDivider()
                NavRow(
                    stringResource(R.string.update_check_now),
                    if (state.checkingForUpdates) stringResource(R.string.update_checking) else null,
                    onClick = { onIntent(SettingsIntent.CheckForUpdatesNow) },
                )
                RowDivider()
                NavRow(stringResource(R.string.settings_source_code), "github.com/stixez/droid-mcp", external = true, onClick = { onIntent(SettingsIntent.OpenSource) })
                RowDivider()
                NavRow(stringResource(R.string.settings_licences), null, onClick = { onIntent(SettingsIntent.ShowLicenses) })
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
        title = { Text(stringResource(R.string.settings_licences)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(R.string.settings_licences_text),
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.padding(top = 12.dp))
                Text(stringResource(R.string.settings_licences_font, stringResource(R.string.app_name)), style = MaterialTheme.typography.titleSmall)
                Text(ofl, style = AppTheme.code.small, modifier = Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_close)) } },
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
            ) { Text(stringResource(R.string.common_save)) }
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
/** Under the VPN switch: where computers reach the phone, or that no VPN is on. */
internal fun vpnStatusText(address: String?): String = when {
    address == null -> Strings.get(R.string.settings_vpn_none)
    isTailscaleAddress(address) -> Strings.get(R.string.settings_vpn_tailscale, address)
    else -> Strings.get(R.string.settings_vpn_other, address)
}

internal fun localNameStatusText(state: SettingsState): Pair<String, Boolean>? = when (val s = state.localNameStatus) {
    is LocalNameState.Active -> Strings.get(R.string.settings_local_name_active, localHost(s.name)) to false
    is LocalNameState.Checking -> Strings.get(R.string.settings_local_name_checking, localHost(s.name)) to false
    is LocalNameState.InUse -> Strings.get(R.string.settings_local_name_in_use, localHost(s.name)) to true
    is LocalNameState.Failed -> Strings.get(R.string.settings_local_name_failed, localHost(s.name), s.reason) to true
    LocalNameState.Off -> Strings.get(
        when {
            state.usbOnly -> R.string.settings_local_name_usb_only
            !state.tls -> R.string.settings_local_name_needs_https
            else -> R.string.settings_local_name_off
        },
    ) to false
}

/** A picker that's missing (no Files app, or a locked-down profile) shouldn't crash the screen. */
private fun Context.launchSafely(launch: () -> Unit) {
    try {
        launch()
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(this, Strings.get(R.string.backup_no_file_picker), Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun BackupDialogs(dialog: BackupDialog, onIntent: (SettingsIntent) -> Unit) {
    val cancel = { onIntent(SettingsIntent.CancelBackup) }
    when (dialog) {
        is BackupDialog.Export -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text(stringResource(R.string.backup_export_title)) },
            text = {
                Column {
                    Text(
                        stringResource(R.string.backup_export_text),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Spacer(Modifier.height(12.dp))
                    PasswordField(dialog.password, stringResource(R.string.backup_password), enabled = !dialog.working) { onIntent(SettingsIntent.EditBackupPassword(it)) }
                    Spacer(Modifier.height(8.dp))
                    PasswordField(dialog.confirm, stringResource(R.string.backup_password_again), enabled = !dialog.working, error = dialog.error) {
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
                            Text(stringResource(R.string.backup_include_secrets), style = MaterialTheme.typography.bodyLarge)
                            Text(
                                stringResource(R.string.backup_include_secrets_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmExport) }, enabled = !dialog.working) {
                    Text(stringResource(if (dialog.working) R.string.backup_saving else R.string.backup_choose_where))
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text(stringResource(R.string.common_cancel)) } },
        )
        is BackupDialog.Unlock -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text(stringResource(R.string.backup_unlock_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.backup_unlock_text), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(12.dp))
                    PasswordField(dialog.password, stringResource(R.string.backup_password), enabled = !dialog.working, error = dialog.error) {
                        onIntent(SettingsIntent.EditBackupPassword(it))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmUnlock) }, enabled = !dialog.working && dialog.password.isNotEmpty()) {
                    Text(stringResource(if (dialog.working) R.string.backup_opening else R.string.common_open))
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text(stringResource(R.string.common_cancel)) } },
        )
        is BackupDialog.ConfirmRestore -> AlertDialog(
            onDismissRequest = { if (!dialog.working) cancel() },
            title = { Text(stringResource(R.string.backup_restore_title)) },
            text = { Text(describeRestore(dialog.contents)) },
            confirmButton = {
                TextButton(onClick = { onIntent(SettingsIntent.ConfirmRestore) }, enabled = !dialog.working) {
                    Text(stringResource(if (dialog.working) R.string.backup_restoring else R.string.backup_restore))
                }
            },
            dismissButton = { TextButton(onClick = cancel, enabled = !dialog.working) { Text(stringResource(R.string.common_cancel)) } },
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
