package io.droidmcp.app.feature.tools

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.toggleable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.R
import io.droidmcp.app.data.tools.ToolSection
import io.droidmcp.app.ui.AppIcons
import io.droidmcp.app.ui.components.APPLYING_TEXT
import io.droidmcp.app.ui.components.Banner
import io.droidmcp.app.ui.components.BannerTone
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.components.SectionHeader
import io.droidmcp.app.ui.components.RowDivider
import io.droidmcp.app.ui.components.SettingsGroup
import io.droidmcp.app.ui.components.SwitchRow
import io.droidmcp.app.ui.components.Tag
import io.droidmcp.app.ui.components.TagRow
import io.droidmcp.app.ui.grant.rememberGrantLauncher
import io.droidmcp.app.ui.theme.AppTheme

@Composable
fun ToolsRoute(viewModel: ToolsViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val grant = rememberGrantLauncher(onReturn = { viewModel.onIntent(ToolsIntent.RefreshPermissions) })
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { viewModel.onIntent(ToolsIntent.RefreshPermissions) }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is ToolsEffect.LaunchGrant -> grant(effect.capability)
            }
        }
    }
    ScreenScaffold(title = stringResource(R.string.tools_title)) { padding ->
        ToolsContent(state, viewModel::onIntent, padding)
    }
}

@Composable
fun ToolsContent(state: ToolsState, onIntent: (ToolsIntent) -> Unit, contentPadding: PaddingValues) {
    if (state.loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    val visible = state.visibleGroups
    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding(),
            bottom = 24.dp,
        ),
    ) {
        item(key = "search") {
            OutlinedTextField(
                value = state.query,
                onValueChange = { onIntent(ToolsIntent.Search(it)) },
                modifier = Modifier.fillMaxWidth(),
                placeholder = {
                    val total = state.groups.sumOf { it.tools.size }
                    Text(pluralStringResource(R.plurals.tools_search_placeholder, total, total))
                },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.query.isNotEmpty()) {
                        IconButton(onClick = { onIntent(ToolsIntent.Search("")) }) {
                            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.tools_clear_search))
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(28.dp),
            )
        }

        item(key = "restart") {
            AnimatedVisibility(state.restartNeeded, enter = fadeIn() + expandVertically(), exit = fadeOut() + shrinkVertically()) {
                Banner(
                    text = APPLYING_TEXT,
                    icon = Icons.Outlined.Restore,
                    tone = BannerTone.Info,
                    modifier = Modifier.padding(top = 12.dp),
                )
            }
        }

        if (state.query.isBlank()) {
            item(key = "behaviour-header") {
                SectionHeader(
                    stringResource(R.string.tools_behaviour),
                    subtitle = pluralStringResource(R.plurals.tools_offered_count, state.offeredCount, state.offeredCount),
                )
            }
            item(key = "behaviour") {
                SettingsGroup {
                    SwitchRow(
                        title = stringResource(R.string.tools_confirm_risky_title),
                        subtitle = stringResource(R.string.tools_confirm_risky_subtitle),
                        checked = state.confirmRiskyCalls,
                        onChange = { onIntent(ToolsIntent.SetConfirmRiskyCalls(it)) },
                    )
                    RowDivider()
                    SwitchRow(
                        title = stringResource(R.string.tools_read_only_title),
                        subtitle = stringResource(R.string.tools_read_only_subtitle),
                        checked = state.readOnly,
                        onChange = { onIntent(ToolsIntent.SetReadOnly(it)) },
                    )
                    RowDivider()
                    SwitchRow(
                        title = stringResource(R.string.tools_file_writes_title),
                        subtitle = stringResource(R.string.tools_file_writes_subtitle),
                        checked = state.allowFileWrites,
                        onChange = { onIntent(ToolsIntent.SetAllowFileWrites(it)) },
                    )
                    RowDivider()
                    SwitchRow(
                        title = stringResource(R.string.tools_notification_history_title),
                        subtitle = stringResource(R.string.tools_notification_history_subtitle),
                        checked = state.keepNotificationHistory,
                        onChange = { onIntent(ToolsIntent.SetKeepNotificationHistory(it)) },
                    )
                }
            }
        }

        val bySection = visible.groupBy { it.section }
        ToolSection.entries.forEach { section ->
            val groups = bySection[section] ?: return@forEach
            item(key = "section-${section.name}") { SectionHeader(section.title) }
            items(groups, key = { it.id }) { group ->
                GroupCard(
                    group = group,
                    expanded = state.isExpanded(group.id),
                    asksFirst = state.confirmRiskyCalls && !state.readOnly,
                    // Read-only mode keeps web tools listed, and they still ask.
                    webAsksFirst = state.confirmRiskyCalls,
                    onIntent = onIntent,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }
        }

        if (visible.isEmpty()) {
            item(key = "empty") {
                Text(
                    stringResource(R.string.tools_no_match, state.query),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 32.dp, start = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun GroupCard(
    group: ToolGroupUi,
    expanded: Boolean,
    asksFirst: Boolean,
    webAsksFirst: Boolean,
    onIntent: (ToolsIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "chevron")
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { onIntent(ToolsIntent.ToggleExpanded(group.id)) }
                    .padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(40.dp)
                        .background(
                            if (group.available && group.anyEnabled) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.surfaceContainerHighest,
                            CircleShape,
                        ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(AppIcons.toolGroup(group.id), contentDescription = null, modifier = Modifier.size(22.dp))
                }
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(group.title, style = MaterialTheme.typography.titleMedium)
                    Text(
                        when {
                            !group.available -> pluralStringResource(R.plurals.tools_group_needs_permission, group.tools.size, group.tools.size)
                            group.enabledCount == group.tools.size -> pluralStringResource(R.plurals.tools_group_count, group.tools.size, group.tools.size)
                            else -> stringResource(R.string.tools_group_enabled_of, group.enabledCount, group.tools.size)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (group.available) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.tertiary,
                    )
                }
                if (group.available) {
                    val enabledOf = stringResource(R.string.tools_group_enabled_of, group.enabledCount, group.tools.size)
                    Switch(
                        checked = group.anyEnabled,
                        onCheckedChange = { onIntent(ToolsIntent.SetGroupEnabled(group.id, it)) },
                        modifier = Modifier.semantics { stateDescription = enabledOf },
                    )
                } else {
                    val capability = group.requiredCapability
                    if (capability != null) {
                        FilledTonalButton(onClick = { onIntent(ToolsIntent.Grant(capability)) }) { Text(stringResource(R.string.common_allow)) }
                    }
                }
                Icon(
                    Icons.Outlined.ExpandMore,
                    contentDescription = stringResource(if (expanded) R.string.tools_collapse else R.string.tools_expand),
                    modifier = Modifier
                        .padding(start = 4.dp)
                        .rotate(rotation),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            AnimatedVisibility(expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                Column(Modifier.padding(bottom = 8.dp)) {
                    group.tools.forEach { tool ->
                        RowDivider()
                        ToolRow(
                            tool,
                            enabled = group.available,
                            asksFirst = if (tool.destructive) asksFirst else webAsksFirst,
                            onChange = { onIntent(ToolsIntent.SetToolEnabled(tool.name, it)) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ToolRow(tool: ToolUi, enabled: Boolean, asksFirst: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = tool.enabled, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(start = 72.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(tool.name, style = AppTheme.code.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                tool.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (tool.readOnly || tool.destructive || tool.openWorld) {
                TagRow(Modifier.padding(top = 6.dp)) {
                    if (tool.readOnly) Tag(stringResource(R.string.tools_tag_read_only))
                    if (tool.destructive || tool.openWorld) {
                        val label = when {
                            asksFirst -> stringResource(R.string.tools_tag_asks_first)
                            tool.destructive -> stringResource(R.string.tools_tag_changes_things)
                            else -> stringResource(R.string.tools_tag_uses_internet)
                        }
                        Tag(label, color = MaterialTheme.colorScheme.tertiaryContainer)
                    }
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = tool.enabled, onCheckedChange = null, enabled = enabled)
    }
}


