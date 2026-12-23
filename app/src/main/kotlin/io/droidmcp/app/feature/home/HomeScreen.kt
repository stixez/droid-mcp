package io.droidmcp.app.feature.home

import io.droidmcp.core.support.CurlCommands
import androidx.compose.material.icons.outlined.Share
import io.droidmcp.app.data.server.localNameSupported
import io.droidmcp.app.data.server.localHost
import io.droidmcp.app.data.server.LocalNameState
import io.droidmcp.app.ui.shareTextFile
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope
import io.droidmcp.app.feature.activity.CallOutcome
import io.droidmcp.app.feature.activity.outcome
import androidx.compose.material.icons.outlined.Block
import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.Usb
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.booleanResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.R
import io.droidmcp.app.data.permissions.Capabilities
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.data.server.ServerStatus
import io.droidmcp.app.ui.grant.rememberGrantLauncher
import io.droidmcp.app.ui.components.FingerprintRow
import io.droidmcp.app.ui.components.Banner
import io.droidmcp.app.ui.components.BannerTone
import io.droidmcp.app.ui.components.CodeBlock
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.components.StatusDot
import io.droidmcp.app.ui.copyText
import io.droidmcp.app.ui.relativeTime
import io.droidmcp.app.ui.grant.startSafely
import kotlinx.coroutines.delay
import io.droidmcp.app.ui.theme.AppTheme
import io.droidmcp.app.ui.text.Strings

@Composable
fun HomeRoute(
    viewModel: HomeViewModel,
    onOpenSettings: () -> Unit,
    onOpenPermissions: () -> Unit,
    onOpenActivity: () -> Unit,
    onOpenComputers: () -> Unit,
    onOpenShared: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val resources = LocalResources.current
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    // Coming back from the grant brings the app to the front, which checks the network again.
    val launchGrant = rememberGrantLauncher(onReturn = {})

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is HomeEffect.Copy -> {
                    val confirmHere = context.copyText(effect.what, effect.text, effect.sensitive)
                    if (confirmHere) snackbar.showSnackbar(resources.getString(R.string.common_copied, effect.what))
                }
                HomeEffect.NavigatePermissions -> onOpenPermissions()
                HomeEffect.NavigateActivity -> onOpenActivity()
                HomeEffect.NavigateComputers -> onOpenComputers()
                HomeEffect.NavigateShared -> onOpenShared()
                is HomeEffect.OpenUrl -> context.startSafely(Intent(Intent.ACTION_VIEW, effect.url.toUri()))
                is HomeEffect.LaunchGrant -> launchGrant(effect.capability)
                is HomeEffect.ShareCertificate -> scope.launch {
                    context.shareTextFile(
                        effect.pem,
                        ConnectionInfo.CERTIFICATE_FILE,
                        "application/x-pem-file",
                        resources.getString(R.string.home_send_certificate),
                    )
                }
            }
        }
    }

    ScreenScaffold(
        title = "droid-mcp",
        snackbarHostState = snackbar,
        actions = {
            IconButton(onClick = onOpenSettings) { Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.common_settings)) }
        },
    ) { padding ->
        HomeContent(state = state, onIntent = viewModel::onIntent, contentPadding = padding)
    }
}

@Composable
fun HomeContent(state: HomeState, onIntent: (HomeIntent) -> Unit, contentPadding: PaddingValues) {
    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 4.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "hero") {
            StatusHero(
                state,
                onToggle = { onIntent(HomeIntent.ToggleServer) },
                onServeHere = { onIntent(HomeIntent.ServeOnThisNetwork) },
            )
        }
        if (state.pausedWhileClosed) {
            item(key = "paused-while-closed") {
                Banner(
                    text = stringResource(R.string.home_paused_while_closed),
                    icon = Icons.Outlined.Wifi,
                    tone = BannerTone.Info,
                    actionLabel = stringResource(R.string.common_allow),
                    onAction = { onIntent(HomeIntent.AllowBackgroundLocation) },
                    dismissLabel = stringResource(R.string.common_not_now),
                    onDismiss = { onIntent(HomeIntent.DismissPausedWhileClosed) },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        val idleMinutes = state.stoppedWhenIdle
        if (idleMinutes != null && state.status is ServerStatus.Stopped) {
            item(key = "stopped-when-idle") {
                Banner(
                    text = stringResource(R.string.home_stopped_when_idle, idleDuration(idleMinutes)),
                    icon = Icons.Outlined.Restore,
                    tone = BannerTone.Info,
                    dismissLabel = stringResource(R.string.common_close),
                    onDismiss = { onIntent(HomeIntent.DismissStoppedWhenIdle) },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        // Banners are separate items only while shown, so hidden ones leave no gaps between cards.
        if (state.restartNeeded) {
            item(key = "restart") {
                Banner(
                    text = stringResource(R.string.components_applying),
                    icon = Icons.Outlined.Restore,
                    tone = BannerTone.Info,
                    modifier = Modifier.animateItem(),
                )
            }
        }

        if (state.missingEssentials.isNotEmpty() && !state.essentialsHintDismissed) {
            item(key = "essentials") {
                // German keeps its nouns capitalised mid-sentence.
                val lowercase = booleanResource(R.bool.home_essentials_lowercase)
                val names = state.missingEssentials.map { id ->
                    Capabilities.get(id).title.let { if (lowercase) it.lowercase() else it }
                }
                val joined = names.joinToString(stringResource(R.string.home_essentials_and))
                Banner(
                    text = stringResource(R.string.home_essentials_hint, joined),
                    icon = Icons.Outlined.Shield,
                    tone = BannerTone.Info,
                    actionLabel = stringResource(R.string.common_allow),
                    onAction = { onIntent(HomeIntent.OpenPermissions) },
                    dismissLabel = stringResource(R.string.common_not_now),
                    onDismiss = { onIntent(HomeIntent.DismissEssentialsHint) },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        state.updateAvailable?.let { version ->
            item(key = "update") {
                Banner(
                    text = stringResource(R.string.home_update_available, version),
                    icon = Icons.Outlined.SystemUpdate,
                    tone = BannerTone.Info,
                    actionLabel = stringResource(R.string.home_update_download),
                    onAction = { onIntent(HomeIntent.OpenUpdate) },
                    dismissLabel = stringResource(R.string.home_update_later),
                    onDismiss = { onIntent(HomeIntent.DismissUpdate) },
                    modifier = Modifier.animateItem(),
                )
            }
        }

        if (state.sharedCount > 0) {
            item(key = "shared") { SharedCard(state.sharedCount, onOpen = { onIntent(HomeIntent.OpenShared) }) }
        }
        item(key = "connect") { ConnectCard(state, onIntent) }
        item(key = "activity") { ActivityCard(state, onOpen = { onIntent(HomeIntent.OpenActivity) }) }
        if (state.examples.isNotEmpty()) {
            item(key = "examples") { ExamplesCard(state.examples, onCopy = { onIntent(HomeIntent.CopyExample(it)) }) }
        }
    }
}

@Composable
private fun StatusHero(state: HomeState, onToggle: () -> Unit, onServeHere: () -> Unit) {
    val status = state.status
    val container by animateColorAsState(
        when (status) {
            is ServerStatus.Running -> MaterialTheme.colorScheme.primaryContainer
            is ServerStatus.Paused -> MaterialTheme.colorScheme.tertiaryContainer
            is ServerStatus.Failed -> MaterialTheme.colorScheme.errorContainer
            else -> MaterialTheme.colorScheme.surfaceContainerHigh
        },
        label = "hero",
    )
    val content = when (status) {
        is ServerStatus.Running -> MaterialTheme.colorScheme.onPrimaryContainer
        is ServerStatus.Paused -> MaterialTheme.colorScheme.onTertiaryContainer
        is ServerStatus.Failed -> MaterialTheme.colorScheme.onErrorContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    Surface(shape = RoundedCornerShape(28.dp), color = container, contentColor = content) {
        Column(Modifier.padding(24.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val (dot, label) = when (status) {
                    is ServerStatus.Running -> MaterialTheme.colorScheme.primary to R.string.home_status_on
                    ServerStatus.Starting -> MaterialTheme.colorScheme.tertiary to R.string.home_status_starting
                    is ServerStatus.Paused -> MaterialTheme.colorScheme.tertiary to R.string.home_status_paused
                    is ServerStatus.Failed -> MaterialTheme.colorScheme.error to R.string.home_status_error
                    ServerStatus.Stopped -> MaterialTheme.colorScheme.outline to R.string.home_status_off
                }
                StatusDot(dot, pulsing = status is ServerStatus.Running)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(
                    when (status) {
                        is ServerStatus.Running -> R.string.home_title_running
                        ServerStatus.Starting -> R.string.home_title_starting
                        is ServerStatus.Paused -> when {
                            status.outsideHours -> R.string.home_title_outside_hours
                            status.canServeHere -> R.string.home_title_serve_here
                            else -> R.string.home_title_waiting_trusted
                        }
                        is ServerStatus.Failed -> R.string.home_title_failed
                        ServerStatus.Stopped -> R.string.home_title_stopped
                    },
                ),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(4.dp))
            when (status) {
                is ServerStatus.Running -> {
                    val host = when (state.route) {
                        Route.Usb -> "localhost"
                        Route.Wifi -> state.wifiName?.let { localHost(it) } ?: state.network?.address
                            ?: stringResource(R.string.home_no_network)
                        Route.Vpn -> state.network?.vpnAddress ?: stringResource(R.string.home_no_network)
                    }
                    Text(
                        pluralStringResource(
                            R.plurals.home_address_tools,
                            status.toolCount,
                            "$host:${status.port}",
                            status.toolCount,
                        ),
                        style = AppTheme.code.medium,
                        color = content.copy(alpha = 0.8f),
                    )
                    Spacer(Modifier.height(10.dp))
                    ConnectionLine(state, content)
                }
                is ServerStatus.Paused -> Text(
                    stringResource(
                        when {
                            // Back by itself at the stated time; a network has nothing to do with it.
                            status.outsideHours -> R.string.home_paused_outside_hours
                            status.canServeHere -> R.string.home_paused_serve_here
                            else -> R.string.home_paused_waiting
                        },
                        // Some reasons already end with a full stop ("... turn on Location.").
                        status.detail.trimEnd('.', '。'),
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
                is ServerStatus.Failed -> Text(status.reason, style = MaterialTheme.typography.bodyMedium)
                else -> Text(
                    stringResource(
                        if (status == ServerStatus.Starting) R.string.home_starting_hint else R.string.home_stopped_hint,
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = content.copy(alpha = 0.8f),
                )
            }
            Spacer(Modifier.height(20.dp))
            if (status is ServerStatus.Paused && status.canServeHere) {
                Button(
                    onClick = onServeHere,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) { Text(stringResource(R.string.home_serve_on_network)) }
                Spacer(Modifier.height(8.dp))
            }
            when (status) {
                is ServerStatus.Running, is ServerStatus.Paused -> OutlinedButton(
                    onClick = onToggle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) { Text(stringResource(R.string.home_stop_server), color = content) }
                ServerStatus.Starting -> OutlinedButton(
                    onClick = onToggle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = content)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.home_starting_cancel), color = content)
                }
                else -> Button(
                    onClick = onToggle,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                ) { Text(stringResource(if (status is ServerStatus.Failed) R.string.common_retry else R.string.home_start_server)) }
            }
        }
    }
}

@Composable
private fun ConnectCard(state: HomeState, onIntent: (HomeIntent) -> Unit) {
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(20.dp)) {
            Text(stringResource(R.string.home_connect_title), style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(16.dp))

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ClientKind.entries.forEachIndexed { index, kind ->
                    SegmentedButton(
                        selected = state.client == kind,
                        onClick = { onIntent(HomeIntent.SelectClient(kind)) },
                        shape = SegmentedButtonDefaults.itemShape(index, ClientKind.entries.size),
                        icon = {},
                    ) { Text(kind.label, maxLines = 1) }
                }
            }

            Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // USB only: the server can't be reached over Wi-Fi, so don't offer it.
                state.routes.forEach { route ->
                    FilterChip(
                        selected = state.route == route,
                        onClick = { onIntent(HomeIntent.SelectRoute(route)) },
                        label = { Text(route.label) },
                    )
                }
            }

            if (state.canUseName) {
                NameOrIpRow(state, onIntent)
            }

            if (!state.isRunning) {
                Spacer(Modifier.height(12.dp))
                Banner(
                    text = stringResource(
                        if ((state.status as? ServerStatus.Paused)?.canServeHere == true) {
                            R.string.home_paused_until_serve_here
                        } else if ((state.status as? ServerStatus.Paused)?.outsideHours == true) {
                            R.string.home_paused_until_hours
                        } else if (state.status is ServerStatus.Paused) {
                            R.string.home_paused_until_trusted
                        } else {
                            R.string.home_start_first
                        },
                    ),
                    icon = Icons.Outlined.PowerSettingsNew,
                    tone = BannerTone.Info,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(instructionFor(state)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))

            val preview = state.configPreview
            if (preview != null) {
                CodeBlock(preview, wrap = state.client == ClientKind.ClaudeCode)
                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { onIntent(HomeIntent.CopyConfig) },
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp),
                    ) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            stringResource(
                                if (state.client == ClientKind.ClaudeCode) R.string.home_copy_command else R.string.home_copy_config,
                            ),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    FilledTonalIconButton(onClick = { onIntent(HomeIntent.ToggleTokenVisible) }, modifier = Modifier.size(48.dp)) {
                        Icon(
                            if (state.tokenVisible) Icons.Outlined.VisibilityOff else Icons.Outlined.Visibility,
                            contentDescription = stringResource(
                                if (state.tokenVisible) R.string.home_hide_token else R.string.home_show_token,
                            ),
                        )
                    }
                }
                if (state.connection?.tls == true) {
                    Spacer(Modifier.height(12.dp))
                    CertificateSteps(state, onIntent)
                }
            } else if (state.connectionKnown) {
                Banner(
                    text = stringResource(R.string.home_no_wifi),
                    icon = Icons.Outlined.WifiOff,
                    tone = BannerTone.Attention,
                )
            }

            if (state.offWifi) {
                Spacer(Modifier.height(12.dp))
                Banner(
                    text = stringResource(R.string.home_off_wifi),
                    icon = Icons.Outlined.WifiOff,
                    tone = BannerTone.Attention,
                )
            }

            if (state.vpnMissing) {
                Spacer(Modifier.height(12.dp))
                Banner(
                    text = stringResource(R.string.home_vpn_missing),
                    icon = Icons.Outlined.WifiOff,
                    tone = BannerTone.Attention,
                )
            }

            if (state.route == Route.Usb) {
                Spacer(Modifier.height(16.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Usb, contentDescription = null, modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.home_usb_first_run), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CodeBlock(ConnectionInfo.adbForwardCommand(state.activePort), Modifier.weight(1f))
                    IconButton(onClick = { onIntent(HomeIntent.CopyAdbForward) }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.home_copy_adb_command))
                    }
                }
            }

            TextButton(
                onClick = { onIntent(HomeIntent.OpenComputers) },
                contentPadding = PaddingValues(horizontal = 0.dp),
                modifier = Modifier.padding(top = 4.dp),
            ) {
                Icon(Icons.Outlined.Devices, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.home_own_tokens))
            }

            state.connection?.let { connection ->
                Spacer(Modifier.height(16.dp))
                DetailRow(label = stringResource(R.string.home_address), value = connection.url, onCopy = { onIntent(HomeIntent.CopyUrl) })
                DetailRow(
                    label = stringResource(R.string.home_token),
                    value = if (state.tokenVisible) connection.token else HomeState.mask(connection.token),
                    onCopy = { onIntent(HomeIntent.CopyToken) },
                )
                Spacer(Modifier.height(12.dp))
                TokenVariable(onCopy = { onIntent(HomeIntent.CopyTokenVariable(it)) })
            }
        }
    }
}

@StringRes
private fun instructionFor(state: HomeState): Int = when (state.client) {
    ClientKind.ClaudeCode -> R.string.home_instruction_claude_code
    ClientKind.Codex -> R.string.home_instruction_codex
    ClientKind.Json -> R.string.home_instruction_json
}

@Composable
private fun DetailRow(label: String, value: String, onCopy: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = AppTheme.code.small, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(onClick = onCopy) { Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.home_copy_detail, label)) }
    }
}

/** What was shared from other apps for the computers to fetch; shown while there is something. */
@Composable
private fun SharedCard(count: Int, onOpen: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.clickable(onClick = onOpen),
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.shared_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    pluralStringResource(R.plurals.home_shared_count, count, count),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ActivityCard(state: HomeState, onOpen: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.clickable(onClick = onOpen),
    ) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.home_activity_title), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                val last = state.lastCall
                if (last == null) {
                    Text(
                        stringResource(R.string.home_activity_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Text(
                        pluralStringResource(
                            R.plurals.home_calls_today,
                            state.callsToday,
                            "${state.callsToday}${if (state.callsTodayCapped) "+" else ""}",
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                        when (last.outcome()) {
                            CallOutcome.Succeeded -> Unit
                            CallOutcome.Failed -> {
                                Icon(
                                    Icons.Outlined.ErrorOutline,
                                    contentDescription = stringResource(R.string.home_call_failed),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                            CallOutcome.Declined, CallOutcome.NotAnswered -> {
                                Icon(
                                    Icons.Outlined.Block,
                                    contentDescription = stringResource(R.string.home_call_did_not_run),
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(6.dp))
                            }
                        }
                        Text(last.toolName, style = AppTheme.code.label)
                        Text(
                            " · " + relativeTime(last.timestamp),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "Is it connected?": the latest call, or a clear note that nothing has called yet. */
@Composable
private fun ConnectionLine(state: HomeState, content: Color) {
    val last = state.lastCall
    // Re-read the clock every 30 s so "2 min ago" stays true without new calls.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (state.waitingForFirstCall || last == null) {
            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp, color = content.copy(alpha = 0.7f))
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.home_waiting_first_call),
                style = MaterialTheme.typography.bodyMedium,
                color = content.copy(alpha = 0.85f),
            )
        } else {
            Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp), tint = content)
            Spacer(Modifier.width(8.dp))
            Text(
                // Minute steps: the clock above only ticks every 30 s, so seconds would be stale.
                stringResource(R.string.home_connected_last_call, relativeTime(last.timestamp, maxOf(now, last.timestamp))),
                style = MaterialTheme.typography.bodyMedium,
                color = content.copy(alpha = 0.85f),
            )
        }
    }
}

/** Example prompts for what's allowed; tap to copy one into the AI chat. */
@Composable
private fun ExamplesCard(examples: List<Int>, onCopy: (String) -> Unit) {
    Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(vertical = 16.dp)) {
            Text(stringResource(R.string.home_examples_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(horizontal = 20.dp))
            Text(
                stringResource(R.string.home_examples_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            )
            examples.forEach { promptRes ->
                val prompt = stringResource(promptRes)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clickable { onCopy(prompt) }
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        Icons.Outlined.ChatBubbleOutline,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(14.dp))
                    Text(stringResource(R.string.home_example_quoted, prompt), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Icon(
                        Icons.Outlined.ContentCopy,
                        contentDescription = stringResource(R.string.common_copy),
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}


/** Under the Wi-Fi chip: the `.local` name or the IP address. */
@Composable
private fun NameOrIpRow(state: HomeState, onIntent: (HomeIntent) -> Unit) {
    val name = (state.localName as? LocalNameState.Active)?.name ?: return
    Column(Modifier.padding(top = 8.dp)) {
        Text(
            if (state.preferIp) {
                stringResource(R.string.home_using_ip)
            } else {
                stringResource(R.string.home_using_name, localHost(name))
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onClick = { onIntent(HomeIntent.SetPreferIp(!state.preferIp)) }, contentPadding = PaddingValues(horizontal = 0.dp)) {
            Text(if (state.preferIp) stringResource(R.string.home_use_name, localHost(name)) else stringResource(R.string.home_use_ip))
        }
    }
}

/** HTTPS: how a client comes to trust the phone's self-signed certificate. */
@Composable
private fun CertificateSteps(state: HomeState, onIntent: (HomeIntent) -> Unit) {
    if (state.certificateChanged) {
        Banner(
            text = stringResource(R.string.home_certificate_changed),
            icon = Icons.Outlined.Lock,
            tone = BannerTone.Attention,
            dismissLabel = stringResource(R.string.home_certificate_changed_dismiss),
            onDismiss = { onIntent(HomeIntent.DismissCertificateChanged) },
        )
        Spacer(Modifier.height(12.dp))
    }
    if (state.certificateMismatch) {
        Banner(
            text = stringResource(
                when {
                    state.vpnUncertified -> R.string.home_certificate_mismatch_vpn
                    localNameSupported -> R.string.home_certificate_mismatch
                    else -> R.string.home_certificate_mismatch_no_name
                },
            ),
            icon = Icons.Outlined.Lock,
            tone = BannerTone.Attention,
        )
        Spacer(Modifier.height(12.dp))
    }
    if (state.tlsCertificate == null) {
        Text(
            stringResource(R.string.home_certificate_pending),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    if (state.client == ClientKind.ClaudeCode) {
        if (state.setupCommand(TrustShell.Posix) != null) {
            OneLineSetup(onCopy = { onIntent(HomeIntent.CopySetupCommand(it)) })
            Spacer(Modifier.height(16.dp))
        }
        Text(
            stringResource(R.string.home_certificate_claude_code, ConnectionInfo.CERTIFICATE_FILE),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TrustShell.entries.forEach { shell ->
            Spacer(Modifier.height(8.dp))
            Text(shell.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                CodeBlock(
                    when (shell) {
                        TrustShell.Posix -> ConnectionInfo.trustCommandPosix()
                        TrustShell.PowerShell -> ConnectionInfo.trustCommandPowerShell()
                    },
                    Modifier.weight(1f),
                    wrap = true,
                )
                IconButton(onClick = { onIntent(HomeIntent.CopyTrustCommand(shell)) }) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.home_copy_shell_command, shell.label))
                }
            }
        }
    } else {
        Text(
            stringResource(R.string.home_certificate_other),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { onIntent(HomeIntent.ShareCertificate) }) {
            Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.home_send_certificate))
        }
        TextButton(onClick = { onIntent(HomeIntent.CopyCertificate) }) { Text(stringResource(R.string.home_copy_certificate)) }
    }
    state.tlsFingerprint?.let { fingerprint ->
        Spacer(Modifier.height(8.dp))
        FingerprintRow(fingerprint, onCopy = { onIntent(HomeIntent.CopyFingerprint) })
    }
}

/**
 * Copy buttons for the one command per shell that saves the certificate, adds the phone and starts
 * Claude Code. The command holds the whole certificate and the token, so it's copied, not shown.
 */
@Composable
internal fun OneLineSetup(onCopy: (TrustShell) -> Unit) {
    Text(
        stringResource(R.string.home_setup_one_line),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ShellCopyButtons(onCopy)
}

/** Optional: the command that puts the token where file links' `curl` commands look for it, for each shell. */
@Composable
internal fun TokenVariable(onCopy: (TrustShell) -> Unit) {
    Text(
        stringResource(R.string.home_token_variable, CurlCommands.TOKEN_VARIABLE),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    ShellCopyButtons(onCopy)
}

@Composable
private fun ShellCopyButtons(onCopy: (TrustShell) -> Unit) {
    Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TrustShell.entries.forEach { shell ->
            OutlinedButton(onClick = { onCopy(shell) }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(shell.label)
            }
        }
    }
}

/** "30 minutes" or "2 hours", for the banner after an idle stop. */
internal fun idleDuration(minutes: Int): String =
    if (minutes % 60 == 0) Strings.plural(R.plurals.home_idle_hours, minutes / 60, minutes / 60)
    else Strings.plural(R.plurals.home_idle_minutes, minutes, minutes)
