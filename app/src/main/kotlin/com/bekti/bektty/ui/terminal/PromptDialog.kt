package com.bekti.bektty.ui.terminal

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.session.PasswordAnswer
import com.bekti.bektty.session.Prompt

/** Shows a connection prompt. Dismissing it answers Cancel. */
@Composable
internal fun PromptDialog(prompt: Prompt<*>, host: String) {
    when (prompt) {
        is Prompt.TrustHost -> TrustDialog(prompt, host)
        is Prompt.Password -> PasswordDialog(prompt, host)
        is Prompt.Questions -> QuestionsDialog(prompt, host)
    }
}

@Composable
private fun TrustDialog(prompt: Prompt.TrustHost, host: String) {
    val cancel = { prompt.reply(null) }
    AlertDialog(
        onDismissRequest = { cancel() },
        title = { Text(stringResource(R.string.trust_title, host)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.trust_body, prompt.endpoint))
                SelectionContainer {
                    Text(
                        "${prompt.algorithm}\n${prompt.fingerprint}",
                        style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { prompt.reply(Unit) }) { Text(stringResource(R.string.trust_action)) }
        },
        dismissButton = { TextButton(onClick = { cancel() }) { Text(stringResource(R.string.cancel)) } }
    )
}

@Composable
private fun PasswordDialog(prompt: Prompt.Password, host: String) {
    val password = rememberTextFieldState()
    var save by rememberSaveable { mutableStateOf(true) }
    val submit = { prompt.reply(PasswordAnswer(password.text.toString(), save)) }
    AlertDialog(
        onDismissRequest = { prompt.reply(null) },
        title = { Text(stringResource(R.string.sign_in_title, host)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(prompt.destination)
                SecretField(
                    password,
                    stringResource(R.string.field_password),
                    error = stringResource(R.string.password_wrong).takeIf { prompt.retry },
                    focus = true,
                    onDone = { submit() }
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = save, onCheckedChange = { save = it })
                    Text(stringResource(R.string.save_password))
                }
            }
        },
        confirmButton = { TextButton(onClick = { submit() }) { Text(stringResource(R.string.sign_in)) } },
        dismissButton = {
            TextButton(onClick = { prompt.reply(null) }) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun QuestionsDialog(prompt: Prompt.Questions, host: String) {
    val answers = remember(prompt) { prompt.questions.map { TextFieldState() } }
    val submit = { prompt.reply(answers.map { it.text.toString() }) }
    AlertDialog(
        onDismissRequest = { prompt.reply(null) },
        title = { Text(prompt.title.ifBlank { stringResource(R.string.sign_in_title, host) }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (prompt.instruction.isNotBlank()) Text(prompt.instruction)
                prompt.questions.forEachIndexed { index, question ->
                    val label = question.text.trim().removeSuffix(":")
                    val last = index == prompt.questions.lastIndex
                    if (question.echo) {
                        OutlinedTextField(
                            state = answers[index],
                            label = { Text(label) },
                            lineLimits = TextFieldLineLimits.SingleLine,
                            onKeyboardAction = { if (last) submit() },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        SecretField(answers[index], label, error = null, focus = index == 0, onDone = {
                            if (last) submit()
                        })
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { submit() }) { Text(stringResource(R.string.continue_action)) } },
        dismissButton = {
            TextButton(onClick = { prompt.reply(null) }) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun SecretField(state: TextFieldState, label: String, error: String?, focus: Boolean, onDone: () -> Unit) {
    val requester = remember { FocusRequester() }
    OutlinedSecureTextField(
        state = state,
        label = { Text(label) },
        isError = error != null,
        supportingText = error?.let { { Text(it) } },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        onKeyboardAction = { onDone() },
        modifier = Modifier.fillMaxWidth().focusRequester(requester)
    )
    if (focus) LaunchedEffect(Unit) { requester.requestFocus() }
}
