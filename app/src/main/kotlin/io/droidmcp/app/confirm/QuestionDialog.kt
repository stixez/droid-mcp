package io.droidmcp.app.confirm

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.droidmcp.app.R
import io.droidmcp.ask.UserQuestion
import io.droidmcp.ask.UserQuestions
import kotlinx.coroutines.delay

/** Shows the oldest question from `ask_user` while the app is open. Approvals go first: they run out sooner. */
@Composable
fun QuestionDialogHost(questions: UserQuestions, confirmations: ConfirmationCenter) {
    val approvals by confirmations.pending.collectAsStateWithLifecycle()
    val waiting by questions.pending.collectAsStateWithLifecycle()
    // Kept here, above the returns: an approval takes the dialog's place while the user is typing.
    var draft by rememberSaveable { mutableStateOf("") }
    var draftFor by rememberSaveable { mutableStateOf("") }
    val question = waiting.firstOrNull() ?: return
    if (approvals.isNotEmpty()) return
    key(question.id) {
        QuestionDialog(
            question,
            typed = if (draftFor == question.id) draft else "",
            onType = {
                draftFor = question.id
                draft = it
            },
            onAnswer = { questions.answer(question.id, it) },
            onDismiss = { questions.dismiss(question.id) },
        )
    }
}

@Composable
private fun QuestionDialog(
    question: UserQuestion,
    typed: String,
    onType: (String) -> Unit,
    onAnswer: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // It can appear under a finger that was about to tap something else.
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(ARM_DELAY_MS)
        armed = true
    }
    val requester = when (val label = question.client) {
        null, "primary", "anonymous" -> stringResource(R.string.approval_requester_any)
        else -> label
    }
    AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(stringResource(R.string.ask_title, requester)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    question.text,
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(bottom = 12.dp),
                )
                question.options.forEach { option ->
                    FilledTonalButton(onClick = { onAnswer(option) }, enabled = armed, modifier = Modifier.fillMaxWidth()) {
                        Text(option, textAlign = TextAlign.Center)
                    }
                }
                OutlinedTextField(
                    value = typed,
                    onValueChange = onType,
                    label = { Text(stringResource(if (question.options.isEmpty()) R.string.ask_your_answer else R.string.ask_other_answer)) },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 4,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onAnswer(typed) }, enabled = armed && typed.isNotBlank()) { Text(stringResource(R.string.ask_send)) }
        },
        dismissButton = {
            // Quieter than the answers, so the eye goes to those first.
            TextButton(
                onClick = onDismiss,
                enabled = armed,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
            ) { Text(stringResource(R.string.ask_dismiss)) }
        },
    )
}

private const val ARM_DELAY_MS = 400L
