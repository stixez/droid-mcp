package io.droidmcp.app.feature.activity

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.ui.components.CodeBlock
import io.droidmcp.app.ui.copyText
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar
import java.util.Date

/**
 * @param title "Activity" as a tab; a computer's name when opened from Computers.
 * @param onBack Shows a back arrow when the screen sits on top of another one.
 */
@Composable
fun ActivityRoute(viewModel: ActivityViewModel, title: String = "Activity", onBack: (() -> Unit)? = null) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is ActivityEffect.ShareJson -> context.shareJson(effect.json)
                ActivityEffect.DeleteExports -> withContext(Dispatchers.IO) { context.deleteExports() }
                is ActivityEffect.Message -> snackbar.showSnackbar(effect.text)
            }
        }
    }

    ScreenScaffold(
        title = title,
        snackbarHostState = snackbar,
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                }
            }
        },
        actions = {
            val hasCalls = state.logEmpty == false
            IconButton(
                onClick = { viewModel.onIntent(ActivityIntent.SetSearchOpen(!state.searchOpen)) },
                enabled = hasCalls,
            ) {
                Icon(
                    if (state.searchOpen) Icons.Outlined.SearchOff else Icons.Outlined.Search,
                    contentDescription = if (state.searchOpen) "Close search" else "Search activity",
                )
            }
            IconButton(onClick = { viewModel.onIntent(ActivityIntent.Export) }, enabled = hasCalls) {
                Icon(
                    Icons.Outlined.IosShare,
                    contentDescription = if (state.clientLocked) "Export this computer's calls as JSON" else "Export as JSON",
                )
            }
            // Clearing deletes every computer's calls, so only offer it on the full log, not one computer's view.
            if (!state.clientLocked) {
                IconButton(onClick = { viewModel.onIntent(ActivityIntent.AskClear) }, enabled = hasCalls) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = "Clear activity")
                }
            }
        },
    ) { padding ->
        ActivityContent(state, viewModel::onIntent, padding)
    }

    state.selected?.let { item ->
        DetailSheet(item, onDismiss = { viewModel.onIntent(ActivityIntent.DismissDetail) })
    }
    if (state.confirmClear) {
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(ActivityIntent.CancelClear) },
            title = { Text("Clear activity?") },
            text = { Text("This deletes the record of every call on this phone. It can't be undone.") },
            confirmButton = {
                TextButton(onClick = { viewModel.onIntent(ActivityIntent.ConfirmClear) }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.onIntent(ActivityIntent.CancelClear) }) { Text("Cancel") }
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ActivityContent(state: ActivityState, onIntent: (ActivityIntent) -> Unit, contentPadding: PaddingValues) {
    if (state.loading) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    if (state.logEmpty == true && !state.filtered && !state.clientLocked) {
        EmptyActivity(Modifier.padding(contentPadding))
        return
    }
    Column(Modifier.padding(top = contentPadding.calculateTopPadding())) {
        // Outside the list, so it's always on screen when opened and asks for focus once per opening.
        if (state.searchOpen) {
            val focus = remember { FocusRequester() }
            LaunchedEffect(Unit) { focus.requestFocus() }
            OutlinedTextField(
                value = state.search,
                onValueChange = { onIntent(ActivityIntent.SetSearch(it)) },
                placeholder = { Text("Tool, argument or error") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 8.dp)
                    .focusRequester(focus),
            )
        }
        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            item(key = "filters") {
                Row(
                    Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    ActivityFilter.entries.forEach { filter ->
                        FilterChip(
                            selected = state.filter == filter,
                            onClick = { onIntent(ActivityIntent.SetFilter(filter)) },
                            label = { Text(filter.label) },
                        )
                    }
                    if (!state.clientLocked && (state.clients.size > 1 || state.client != null)) {
                        MenuChip(
                            label = state.client?.let { clientName(it) } ?: "Any computer",
                            selected = state.client != null,
                            options = listOf(null to "Any computer") + state.clients.map { it to (clientName(it) ?: it) },
                            onSelect = { onIntent(ActivityIntent.SetClient(it)) },
                        )
                    }
                    if (state.tools.size > 1 || state.tool != null) {
                        MenuChip(
                            label = state.tool ?: "Any tool",
                            selected = state.tool != null,
                            options = listOf(null to "Any tool") + state.tools.map { it to it },
                            onSelect = { onIntent(ActivityIntent.SetTool(it)) },
                        )
                    }
                }
            }
            if (state.error != null) {
                // Inline, with the filters still above it, so the user can change what caused it.
                item(key = "error") {
                    Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Spacer(Modifier.width(12.dp))
                        Text(
                            state.error + " Try other filters or a shorter search.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                return@LazyColumn
            }
            state.days.forEach { day ->
                stickyHeader(key = "day-${day.dayStart}") {
                    Text(
                        dayLabel(day.dayStart),
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(horizontal = 20.dp, vertical = 10.dp),
                    )
                }
                items(day.items, key = { it.key }) { item ->
                    ActivityRow(item, onClick = { onIntent(ActivityIntent.Select(item)) })
                }
            }
            if (state.visible.isEmpty()) {
                item(key = "no-match") {
                    Column(Modifier.padding(20.dp)) {
                        Text(
                            if (state.filtered) "No calls match these filters." else "No calls from this computer yet.",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (state.filtered) {
                            TextButton(onClick = { onIntent(ActivityIntent.ClearFilters) }, contentPadding = PaddingValues(0.dp)) {
                                Text("Clear filters")
                            }
                        }
                    }
                }
            }
            // Also when nothing is visible: Failed and Didn't run narrow the newest rows in memory,
            // so older matches can exist past the cap.
            if (state.capped) {
                item(key = "capped") {
                    Text(
                        "Only the newest ${state.feedLimit} matching calls are checked. Narrow the filters to find older ones, " +
                            if (state.clientLocked) "or export this computer's log." else "or export the full log.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(20.dp),
                    )
                }
            }
        }
    }
}

/** A filter chip that opens a menu of [options] (value to label). */
@Composable
private fun MenuChip(label: String, selected: Boolean, options: List<Pair<String?, String>>, onSelect: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        FilterChip(
            selected = selected,
            onClick = { open = true },
            label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = { Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text) },
                    onClick = {
                        open = false
                        onSelect(value)
                    },
                )
            }
        }
    }
}

@Composable
private fun ActivityRow(item: ActivityItem, onClick: () -> Unit) {
    val context = LocalContext.current
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val outcome = item.outcome
        val (container, tint, icon) = when (outcome) {
            CallOutcome.Succeeded -> Triple(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer, Icons.Outlined.Check)
            CallOutcome.Declined -> Triple(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer, Icons.Outlined.Block)
            CallOutcome.NotAnswered -> Triple(MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer, Icons.Outlined.HourglassEmpty)
            CallOutcome.Failed -> Triple(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer, Icons.Outlined.ErrorOutline)
        }
        Box(
            Modifier
                .size(32.dp)
                .background(container, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                icon,
                contentDescription = outcome.label,
                tint = tint,
                modifier = Modifier.size(18.dp),
            )
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(item.toolName, style = AppTheme.code.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when (outcome) {
                    CallOutcome.Declined -> "You declined this"
                    CallOutcome.NotAnswered -> item.reason ?: outcome.label
                    CallOutcome.Failed -> item.error ?: outcome.label
                    CallOutcome.Succeeded -> listOfNotNull(clientName(item.client), "${item.durationMs} ms").joinToString(" · ")
                },
                style = MaterialTheme.typography.bodySmall,
                color = outcome.color(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(12.dp))
        Text(
            DateFormat.getTimeFormat(context).format(Date(item.timestamp)),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailSheet(item: ActivityItem, onDismiss: () -> Unit) {
    val context = LocalContext.current
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 24.dp),
        ) {
            Text(item.toolName, style = AppTheme.code.label.copy(fontSize = MaterialTheme.typography.titleLarge.fontSize))
            Spacer(Modifier.height(4.dp))
            Text(
                when (item.outcome) {
                    CallOutcome.Declined -> "Declined on the phone"
                    else -> item.outcome.label
                },
                style = MaterialTheme.typography.labelLarge,
                color = if (item.outcome == CallOutcome.Succeeded) MaterialTheme.colorScheme.primary else item.outcome.color(),
            )
            Spacer(Modifier.height(16.dp))
            DetailLine("When", DateUtils.formatDateTime(context, item.timestamp, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME))
            DetailLine("Client", clientName(item.client) ?: "This phone")
            DetailLine("Took", "${item.durationMs} ms")
            if (item.error != null) {
                Spacer(Modifier.height(16.dp))
                SheetLabel(if (item.outcome == CallOutcome.Failed) "Error" else "Reason", copyText = item.error)
                Text(item.error, style = AppTheme.code.medium, color = MaterialTheme.colorScheme.error)
            }
            Spacer(Modifier.height(16.dp))
            SheetLabel("Arguments", copyText = item.arguments)
            CodeBlock(item.arguments ?: "None", wrap = true)
        }
    }
}

/** Section label in the detail sheet, with a copy button when there's something to copy. */
@Composable
private fun SheetLabel(label: String, copyText: String?) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        if (copyText != null) {
            IconButton(onClick = { context.copyText(label, copyText, sensitive = false) }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = "Copy ${label.lowercase()}", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun DetailLine(label: String, value: String) {
    Row(Modifier.padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(72.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun EmptyActivity(modifier: Modifier = Modifier) {
    MessageState(
        Icons.Outlined.History,
        "Nothing yet",
        "Every tool a client calls shows up here, with what it asked for and how it went. Kept for 7 days.",
        modifier,
    )
}

/** A centered icon, title and explanation for screens with nothing to list. */
@Composable
private fun MessageState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(72.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(32.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

private val CallOutcome.label: String
    get() = when (this) {
        CallOutcome.Succeeded -> "Succeeded"
        CallOutcome.Failed -> "Failed"
        CallOutcome.Declined -> "Declined"
        CallOutcome.NotAnswered -> "Didn't run"
    }

@Composable
private fun CallOutcome.color(): Color = when (this) {
    CallOutcome.Succeeded -> MaterialTheme.colorScheme.onSurfaceVariant
    CallOutcome.Declined, CallOutcome.NotAnswered -> MaterialTheme.colorScheme.tertiary
    CallOutcome.Failed -> MaterialTheme.colorScheme.error
}

internal fun clientName(label: String?): String? = when (label) {
    null -> null
    "primary" -> "Shared token"
    "anonymous" -> "Unauthenticated client"
    else -> label
}

@Composable
private fun dayLabel(dayStart: Long): String {
    val context = LocalContext.current
    return when {
        DateUtils.isToday(dayStart) -> "Today"
        DateUtils.isToday(Calendar.getInstance().apply { timeInMillis = dayStart; add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis) -> "Yesterday"
        else -> DateUtils.formatDateTime(context, dayStart, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
    }
}

/** Exports hold message text and contact names; keep only the newest, and none after a clear. */
private fun Context.deleteExports() {
    File(cacheDir, EXPORT_DIR).listFiles()?.forEach { it.delete() }
}

private suspend fun Context.shareJson(json: String) {
    val file = withContext(Dispatchers.IO) {
        deleteExports()
        val dir = File(cacheDir, EXPORT_DIR).apply { mkdirs() }
        File(dir, "droid-mcp-activity-${System.currentTimeMillis()}.json").apply { writeText(json) }
    }
    val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
    val send = Intent(Intent.ACTION_SEND)
        .setType("application/json")
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    startActivity(Intent.createChooser(send, "Export activity"))
}

private const val EXPORT_DIR = "exports"
