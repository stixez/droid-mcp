package io.droidmcp.app.feature.computers

import io.droidmcp.app.feature.home.TokenVariable
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.semantics.Role
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.ui.state.ToggleableState
import io.droidmcp.app.data.settings.AccessLevel
import io.droidmcp.app.data.settings.ApprovalLevel
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Laptop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import io.droidmcp.app.feature.home.OneLineSetup
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.R
import io.droidmcp.app.data.server.ConnectionInfo
import io.droidmcp.app.ui.components.CodeBlock
import io.droidmcp.app.ui.components.RowDivider
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.components.SettingsGroup
import io.droidmcp.app.ui.copyText
import io.droidmcp.app.ui.relativeTime
import io.droidmcp.app.ui.text.Strings
import io.droidmcp.app.ui.theme.AppTheme

@Composable
fun ComputersRoute(viewModel: ComputersViewModel, onBack: () -> Unit, onOpenActivity: (String) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }
    val resources = LocalResources.current
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is ComputersEffect.Copy -> if (context.copyText(effect.what, effect.text, sensitive = true)) {
                    snackbar.showSnackbar(resources.getString(R.string.common_copied, effect.what))
                }
                is ComputersEffect.Message -> snackbar.showSnackbar(effect.text)
                is ComputersEffect.OpenActivity -> onOpenActivity(effect.name)
            }
        }
    }
    ScreenScaffold(
        title = stringResource(R.string.computers_title),
        snackbarHostState = snackbar,
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(top = padding.calculateTopPadding()),
        ) {
            ComputersContent(state, viewModel::onIntent)
            ExtendedFloatingActionButton(
                onClick = { viewModel.onIntent(ComputersIntent.AskAdd) },
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.computers_add)) },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            )
        }
    }

    state.nameInput?.let { name -> AddDialog(name, state.nameError, offerBrowser = state.browserUrl != null, viewModel::onIntent) }
    state.browserWait?.let { BrowserWaitDialog(it, viewModel::onIntent) }
    state.confirmRevoke?.let { name ->
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(ComputersIntent.CancelRevoke) },
            title = { Text(stringResource(R.string.computers_disconnect_title, name)) },
            text = { Text(stringResource(R.string.computers_disconnect_text)) },
            confirmButton = { TextButton(onClick = { viewModel.onIntent(ComputersIntent.ConfirmRevoke) }) { Text(stringResource(R.string.computers_disconnect)) } },
            dismissButton = { TextButton(onClick = { viewModel.onIntent(ComputersIntent.CancelRevoke) }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    state.confirmReplace?.let { name ->
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(ComputersIntent.CancelReplaceToken) },
            title = { Text(stringResource(R.string.computers_replace_title, name)) },
            text = { Text(stringResource(R.string.computers_replace_text, name)) },
            confirmButton = { TextButton(onClick = { viewModel.onIntent(ComputersIntent.ConfirmReplaceToken) }) { Text(stringResource(R.string.computers_replace)) } },
            dismissButton = { TextButton(onClick = { viewModel.onIntent(ComputersIntent.CancelReplaceToken) }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (state.showing != null) CommandSheet(state, viewModel::onIntent)
    state.chooser?.let { ChooserDialog(it, viewModel::onIntent) }
}

/** Pure: one line saying what [computer] may use. */
internal fun accessSummary(computer: ComputerUi): String = when (computer.access) {
    AccessLevel.Everything -> Strings.get(R.string.computers_access_summary_everything)
    AccessLevel.ReadOnly -> Strings.get(R.string.computers_access_summary_read_only)
    AccessLevel.Chosen -> when (computer.chosenCount) {
        0 -> Strings.get(R.string.computers_access_summary_none)
        else -> Strings.plural(R.plurals.computers_access_summary_chosen, computer.chosenCount, computer.chosenCount)
    }
}

@Composable
private fun ComputersContent(state: ComputersState, onIntent: (ComputersIntent) -> Unit) {
    LazyColumn(contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp)) {
        item(key = "intro") {
            Text(
                stringResource(R.string.computers_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp),
            )
        }
        if (state.computers.isEmpty()) {
            item(key = "empty") {
                Column(Modifier.fillMaxWidth().padding(top = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(
                        Modifier
                            .size(72.dp)
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Outlined.Laptop, contentDescription = null, modifier = Modifier.size(32.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(stringResource(R.string.computers_empty), style = MaterialTheme.typography.titleLarge)
                }
            }
        } else {
            item(key = "list") {
                SettingsGroup {
                    state.computers.forEachIndexed { index, computer ->
                        if (index > 0) RowDivider()
                        ComputerRow(computer, onIntent)
                    }
                }
            }
        }
    }
}

@Composable
private fun ComputerRow(computer: ComputerUi, onIntent: (ComputersIntent) -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onIntent(ComputersIntent.Show(computer.name)) }
            .padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Laptop, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(computer.name, style = MaterialTheme.typography.titleMedium)
            Text(
                computer.lastUsed?.let {
                    stringResource(R.string.computers_last_used, relativeTime(it))
                } ?: stringResource(
                    R.string.computers_added_not_used,
                    DateUtils.formatDateTime(context, computer.createdAt, DateUtils.FORMAT_SHOW_DATE),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (computer.access != AccessLevel.Everything) {
                Text(
                    accessSummary(computer),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            approvalsSummary(computer.approvals)?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.tertiary)
            }
        }
        IconButton(onClick = { onIntent(ComputersIntent.AskRevoke(computer.name)) }) {
            Icon(Icons.Outlined.DeleteOutline, contentDescription = stringResource(R.string.computers_disconnect_description, computer.name))
        }
    }
}

@Composable
private fun AddDialog(name: String, error: String?, offerBrowser: Boolean, onIntent: (ComputersIntent) -> Unit) {
    AlertDialog(
        onDismissRequest = { onIntent(ComputersIntent.CancelAdd) },
        title = { Text(stringResource(R.string.computers_add)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { onIntent(ComputersIntent.EditName(it)) },
                    label = { Text(stringResource(R.string.computers_name_label)) },
                    placeholder = { Text(stringResource(R.string.computers_name_placeholder)) },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onIntent(ComputersIntent.ConfirmAdd) }),
                )
                if (offerBrowser) {
                    OutlinedButton(onClick = { onIntent(ComputersIntent.ConnectInBrowser) }, modifier = Modifier.padding(top = 16.dp)) {
                        Text(stringResource(R.string.computers_browser_use))
                    }
                    Text(
                        stringResource(R.string.computers_browser_use_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = { onIntent(ComputersIntent.ConfirmAdd) }) { Text(stringResource(R.string.computers_create_token)) } },
        dismissButton = { TextButton(onClick = { onIntent(ComputersIntent.CancelAdd) }) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@Composable
private fun BrowserWaitDialog(wait: BrowserWait, onIntent: (ComputersIntent) -> Unit) {
    AlertDialog(
        // A stray tap beside it shouldn't end what the computer is waiting for.
        onDismissRequest = {},
        title = { Text(stringResource(R.string.computers_connect_title, wait.name)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                wait.forwardCommand?.let {
                    Text(stringResource(R.string.computers_browser_usb))
                    CodeBlock(it, Modifier.padding(vertical = 8.dp), wrap = true)
                }
                Text(stringResource(R.string.computers_browser_open, wait.name))
                CodeBlock(wait.url, Modifier.padding(vertical = 8.dp), wrap = true)
                if (wait.requests.isEmpty()) {
                    Text(stringResource(R.string.computers_browser_waiting), color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Text(stringResource(R.string.computers_browser_compare))
                }
                wait.requests.forEach { request ->
                    Text(spacedCode(request.code), style = MaterialTheme.typography.displaySmall, modifier = Modifier.padding(top = 16.dp))
                    Text(
                        stringResource(R.string.computers_browser_from, request.address),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onIntent(ComputersIntent.AllowBrowser(request.id)) }) { Text(stringResource(R.string.computers_browser_allow)) }
                        TextButton(onClick = { onIntent(ComputersIntent.RefuseBrowser(request.id)) }) { Text(stringResource(R.string.computers_browser_refuse)) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onIntent(ComputersIntent.CancelBrowser) }) { Text(stringResource(R.string.common_cancel)) } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CommandSheet(state: ComputersState, onIntent: (ComputersIntent) -> Unit) {
    val computer = state.showing ?: return
    val connection = state.showingConnection ?: return
    ModalBottomSheet(
        onDismissRequest = { onIntent(ComputersIntent.HideCommand) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 24.dp),
        ) {
            Text(stringResource(R.string.computers_connect_title, computer.name), style = MaterialTheme.typography.titleLarge)
            Text(
                stringResource(R.string.computers_connect_text, computer.name),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
            )
            CodeBlock(connection.claudeCodeCommand(), wrap = true)
            if (state.tls) {
                Text(
                    stringResource(R.string.computers_connect_tls, computer.name),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
                if (state.canSetUpInOneLine) {
                    Spacer(Modifier.height(12.dp))
                    OneLineSetup(onCopy = { onIntent(ComputersIntent.CopySetup(it)) })
                }
            }
            if (!state.usbOnly && state.host == null && state.localName == null) {
                Text(
                    stringResource(R.string.computers_connect_no_address),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Row(Modifier.padding(top = 16.dp)) {
                Button(onClick = { onIntent(ComputersIntent.CopyCommand) }, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.computers_copy_command))
                }
                Spacer(Modifier.width(8.dp))
                OutlinedButton(onClick = { onIntent(ComputersIntent.CopyJson) }) { Text(stringResource(R.string.computers_copy_json)) }
            }
            if (state.usbOnly) {
                Text(
                    stringResource(R.string.home_usb_first_run),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CodeBlock(ConnectionInfo.adbForwardCommand(state.port), Modifier.weight(1f))
                    IconButton(onClick = { onIntent(ComputersIntent.CopyAdbForward) }) {
                        Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.home_copy_adb_command))
                    }
                }
            }
            Spacer(Modifier.height(16.dp))
            TokenVariable(onCopy = { onIntent(ComputersIntent.CopyTokenVariable(it)) })
            state.showingUi?.let {
                AccessSection(it, state.presets.keys, state.presetOf(it), onIntent)
                ApprovalsSection(it, onIntent)
            }
            Row(Modifier.padding(top = 8.dp)) {
                TextButton(onClick = { onIntent(ComputersIntent.OpenActivity(computer.name)) }) {
                    Icon(Icons.Outlined.History, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.computers_view_activity))
                }
                TextButton(onClick = { onIntent(ComputersIntent.AskReplaceToken(computer.name)) }) {
                    Icon(Icons.Outlined.Key, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.computers_new_token))
                }
            }
        }
    }
}

@Composable
private fun AccessSection(
    computer: ComputerUi,
    presets: Set<ToolPreset>,
    current: ToolPreset?,
    onIntent: (ComputersIntent) -> Unit,
) {
    Text(
        stringResource(R.string.computers_access_title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 24.dp, bottom = 4.dp),
    )
    Column(Modifier.selectableGroup()) {
        AccessOption(
            title = stringResource(R.string.computers_access_everything),
            subtitle = stringResource(R.string.computers_access_everything_subtitle),
            selected = computer.access == AccessLevel.Everything,
            onClick = { onIntent(ComputersIntent.SetAccess(computer.name, AccessLevel.Everything)) },
        )
        AccessOption(
            title = stringResource(R.string.computers_access_read_only),
            subtitle = stringResource(R.string.computers_access_read_only_subtitle),
            selected = computer.access == AccessLevel.ReadOnly,
            onClick = { onIntent(ComputersIntent.SetAccess(computer.name, AccessLevel.ReadOnly)) },
        )
        AccessOption(
            title = stringResource(R.string.computers_access_chosen),
            subtitle = if (computer.access == AccessLevel.Chosen) {
                accessSummary(computer)
            } else {
                stringResource(R.string.computers_access_chosen_subtitle)
            },
            selected = computer.access == AccessLevel.Chosen,
            onClick = { onIntent(ComputersIntent.SetAccess(computer.name, AccessLevel.Chosen)) },
        )
    }
    if (computer.access == AccessLevel.Chosen) {
        TextButton(onClick = { onIntent(ComputersIntent.OpenChooser(computer.name)) }, modifier = Modifier.padding(start = 40.dp)) {
            Text(stringResource(R.string.computers_change_tools))
        }
    }
    if (presets.isNotEmpty()) {
        Text(
            stringResource(R.string.computers_presets_title),
            style = MaterialTheme.typography.labelLarge,
            modifier = Modifier.padding(top = 8.dp),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            presets.forEach { preset ->
                FilterChip(
                    selected = preset == current,
                    onClick = { onIntent(ComputersIntent.ApplyPreset(computer.name, preset)) },
                    label = { Text(preset.title) },
                )
            }
        }
        Text(
            stringResource(R.string.computers_presets_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
    Text(
        stringResource(R.string.computers_access_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 4.dp),
    )
}

/** One line for the list, or null for the usual "as the phone says". */
internal fun approvalsSummary(level: ApprovalLevel): String? = when (level) {
    ApprovalLevel.Phone -> null
    ApprovalLevel.Risky -> Strings.get(R.string.computers_approvals_summary_risky)
    ApprovalLevel.Every -> Strings.get(R.string.computers_approvals_summary_every)
}

@Composable
private fun ApprovalsSection(computer: ComputerUi, onIntent: (ComputersIntent) -> Unit) {
    Text(
        stringResource(R.string.computers_approvals_title),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(top = 24.dp, bottom = 4.dp),
    )
    Column(Modifier.selectableGroup()) {
        listOf(
            Triple(ApprovalLevel.Phone, R.string.computers_approvals_phone, R.string.computers_approvals_phone_subtitle),
            Triple(ApprovalLevel.Risky, R.string.computers_approvals_risky, R.string.computers_approvals_risky_subtitle),
            Triple(ApprovalLevel.Every, R.string.computers_approvals_every, R.string.computers_approvals_every_subtitle),
        ).forEach { (level, title, subtitle) ->
            AccessOption(
                title = stringResource(title),
                subtitle = stringResource(subtitle),
                selected = computer.approvals == level,
                onClick = { onIntent(ComputersIntent.SetApprovals(computer.name, level)) },
            )
        }
    }
}

@Composable
private fun AccessOption(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ChooserDialog(chooser: ToolChooser, onIntent: (ComputersIntent) -> Unit) {
    AlertDialog(
        onDismissRequest = { onIntent(ComputersIntent.CancelChoices) },
        title = { Text(stringResource(R.string.computers_chooser_title, chooser.computer)) },
        text = {
            Column {
                OutlinedTextField(
                    value = chooser.query,
                    onValueChange = { onIntent(ComputersIntent.SearchChooser(it)) },
                    placeholder = { Text(stringResource(R.string.computers_chooser_search)) },
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    pluralStringResource(R.plurals.computers_chooser_count, chooser.selected.size, chooser.selected.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
                )
                if (chooser.groups.isEmpty()) {
                    Text(stringResource(R.string.computers_chooser_empty), style = MaterialTheme.typography.bodyMedium)
                }
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    chooser.visibleGroups.forEach { group ->
                        item(key = "g:" + group.id) {
                            val chosen = group.tools.count { it.name in chooser.selected }
                            val state = when (chosen) {
                                0 -> ToggleableState.Off
                                group.tools.size -> ToggleableState.On
                                else -> ToggleableState.Indeterminate
                            }
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        value = state == ToggleableState.On,
                                        role = Role.Checkbox,
                                        onValueChange = { onIntent(ComputersIntent.SetChoiceGroup(group.id, state != ToggleableState.On)) },
                                    )
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                TriStateCheckbox(state = state, onClick = null)
                                Spacer(Modifier.width(12.dp))
                                Text(group.title, style = MaterialTheme.typography.titleSmall)
                            }
                        }
                        items(group.tools, key = { "t:" + group.id + ":" + it.name }) { tool ->
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .toggleable(
                                        value = tool.name in chooser.selected,
                                        role = Role.Checkbox,
                                        onValueChange = { onIntent(ComputersIntent.ToggleChoice(tool.name)) },
                                    )
                                    .padding(start = 28.dp, top = 2.dp, bottom = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = tool.name in chooser.selected, onCheckedChange = null)
                                Spacer(Modifier.width(12.dp))
                                Text(tool.name, style = AppTheme.code.medium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onIntent(ComputersIntent.SaveChoices) }) { Text(stringResource(R.string.common_save)) } },
        dismissButton = { TextButton(onClick = { onIntent(ComputersIntent.CancelChoices) }) { Text(stringResource(R.string.common_cancel)) } },
    )
}
