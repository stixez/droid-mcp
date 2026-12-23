package io.droidmcp.app.feature.shared

import android.text.format.Formatter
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.automirrored.outlined.Notes
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.droidmcp.app.R
import io.droidmcp.app.ui.components.Banner
import io.droidmcp.app.ui.components.BannerTone
import io.droidmcp.app.ui.components.ScreenScaffold
import io.droidmcp.app.ui.relativeTime
import io.droidmcp.share.SharedInbox
import io.droidmcp.share.SharedItem
import kotlinx.coroutines.delay

/** What was shared from other apps: right after a share, and later from Home. */
@Composable
fun SharedRoute(viewModel: SharedViewModel, onBack: () -> Unit, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    ScreenScaffold(
        title = stringResource(R.string.shared_title),
        modifier = modifier,
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
        },
        actions = {
            IconButton(onClick = { viewModel.onIntent(SharedIntent.AskClear) }, enabled = !state.items.isNullOrEmpty() && !state.saving) {
                Icon(Icons.Outlined.DeleteSweep, contentDescription = stringResource(R.string.shared_delete_all))
            }
        },
    ) { padding ->
        SharedContent(state, viewModel::onIntent, padding)
    }
    if (state.confirmClear) {
        AlertDialog(
            onDismissRequest = { viewModel.onIntent(SharedIntent.CancelClear) },
            title = { Text(stringResource(R.string.shared_delete_all_title)) },
            text = { Text(stringResource(R.string.shared_delete_all_text)) },
            confirmButton = {
                TextButton(onClick = { viewModel.onIntent(SharedIntent.ConfirmClear) }) { Text(stringResource(R.string.shared_delete_all)) }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.onIntent(SharedIntent.CancelClear) }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@Composable
fun SharedContent(state: SharedState, onIntent: (SharedIntent) -> Unit, contentPadding: PaddingValues) {
    val items = state.items
    if (items == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = contentPadding.calculateTopPadding() + 4.dp,
            bottom = 24.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        val unsure = state.unsure
        if (unsure != null) {
            item(key = "unsure") { UnsureCard(unsure, onAnswer = { onIntent(SharedIntent.AnswerUnsure(it)) }) }
        } else if (state.saving) {
            item(key = "saving") { SavingCard(state) }
        }
        items(state.problems, key = { "problem-$it" }) { problem ->
            Banner(stringResource(problem), Icons.Outlined.ErrorOutline, tone = BannerTone.Attention)
        }
        val paused = state.pausedReason
        // "Ask your AI" only when it can get at them.
        if (!state.saving && !state.result?.saved.isNullOrEmpty() && !state.serverOff && paused == null) {
            item(key = "saved") { Banner(stringResource(R.string.shared_saved), Icons.Outlined.CheckCircle) }
        }
        if (state.serverOff && (items.isNotEmpty() || state.saving)) {
            item(key = "server-off") {
                Banner(
                    stringResource(R.string.shared_server_off),
                    Icons.Outlined.PowerSettingsNew,
                    actionLabel = stringResource(R.string.shared_start_server),
                    onAction = { onIntent(SharedIntent.StartServer) },
                )
            }
        }
        if (paused != null && (items.isNotEmpty() || state.saving)) {
            item(key = "server-paused") {
                Banner(stringResource(R.string.shared_server_paused, paused), Icons.Outlined.PauseCircle, tone = BannerTone.Attention)
            }
        }
        if (items.isEmpty() && !state.saving) {
            item(key = "empty") { EmptyShared() }
        }
        items(items, key = { it.id }) { item ->
            SharedRow(item, onDelete = { onIntent(SharedIntent.Delete(item.id)) }, modifier = Modifier.animateItem())
        }
        if (items.isNotEmpty()) {
            item(key = "about") {
                Text(
                    stringResource(R.string.shared_about, SharedInbox.KEEP_DAYS),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                )
            }
        }
    }
}

/** Asks about files the sending app may not be allowed to read itself: it could be after a contact or photo. */
@Composable
private fun UnsureCard(names: List<String>, onAnswer: (Boolean) -> Unit) {
    // Another app can bring this screen up under a finger that was about to tap: ignore taps for a
    // moment each time it comes to the front.
    var armed by remember { mutableStateOf(false) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            armed = false
            delay(ARM_DELAY_MS)
            armed = true
        }
    }
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 8.dp, bottom = 8.dp)) {
            Text(stringResource(R.string.shared_unsure_title), style = MaterialTheme.typography.titleMedium)
            Text(
                names.take(MAX_UNSURE_NAMES).joinToString("\n") + if (names.size > MAX_UNSURE_NAMES) "\n+${names.size - MAX_UNSURE_NAMES}" else "",
                style = MaterialTheme.typography.bodyLarge,
                maxLines = MAX_UNSURE_NAMES + 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp, end = 8.dp),
            )
            Text(stringResource(R.string.shared_unsure_text), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp, end = 8.dp))
            Row(Modifier.align(Alignment.End).padding(top = 8.dp)) {
                TextButton(onClick = { onAnswer(false) }, enabled = armed) { Text(stringResource(R.string.shared_unsure_no)) }
                TextButton(onClick = { onAnswer(true) }, enabled = armed) { Text(stringResource(R.string.common_save)) }
            }
        }
    }
}

@Composable
private fun SavingCard(state: SharedState) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Column(Modifier.padding(16.dp)) {
            val progress = state.progress
            val name = progress?.name
            Text(
                when {
                    progress == null || name == null -> stringResource(R.string.shared_saving)
                    progress.count > 1 -> stringResource(R.string.shared_saving_of, progress.index + 1, progress.count, name)
                    else -> stringResource(R.string.shared_saving_one, name)
                },
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(stringResource(R.string.shared_saving_keep_open), style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
            val fraction = state.fraction
            if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun SharedRow(item: SharedItem, onDelete: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val title = item.name ?: item.preview?.trim() ?: item.id
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(iconFor(item), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (item.name != null && item.preview != null) {
                    Text(
                        item.preview!!.trim(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val time = relativeTime(item.sharedAt)
                Text(
                    if (item.kind == SharedItem.Kind.File) stringResource(R.string.shared_size_and_time, Formatter.formatShortFileSize(context, item.sizeBytes), time) else time,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            IconButton(onClick = onDelete) { Icon(Icons.Outlined.Delete, contentDescription = stringResource(R.string.shared_delete, title)) }
        }
    }
}

@Composable
private fun EmptyShared() {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 64.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(40.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(stringResource(R.string.shared_empty_title), style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 16.dp))
        Text(
            stringResource(R.string.shared_empty_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp),
        )
    }
}

private const val MAX_UNSURE_NAMES = 4
private const val ARM_DELAY_MS = 1_000L

private fun iconFor(item: SharedItem): ImageVector = when {
    item.kind == SharedItem.Kind.Text -> Icons.AutoMirrored.Outlined.Notes
    item.mimeType.startsWith("image/") -> Icons.Outlined.Image
    item.mimeType.startsWith("video/") -> Icons.Outlined.Movie
    else -> Icons.AutoMirrored.Outlined.InsertDriveFile
}
