package com.kreativekoala.echonote.feedback

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kreativekoala.echonote.R
import com.kreativekoala.usersignal.Answer
import com.kreativekoala.usersignal.FieldMode
import com.kreativekoala.usersignal.QuestionType

/**
 * Draws the pending "What is not working for you?" question, if any: chips, an optional note, Send / Not now / Don't ask again.
 * Placed once at the root of MainActivity's content. Every outcome calls the handle method and then [ExitFeedback.finished], which
 * sends at once. All text comes from string resources (strings_exit_feedback.xml + the lifecycle question's strings), so every
 * language the app ships is covered.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ExitFeedbackHost() {
    val handle by ExitFeedback.pending.collectAsState()
    val h = handle ?: return
    val question = h.form.questions.firstOrNull { it.type == QuestionType.CHIPS } ?: return
    var chosen by remember(h) { mutableStateOf<String?>(null) }
    var note by remember(h) { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = { h.dismiss(); ExitFeedback.finished(h) },
        title = { Text(stringResource(R.string.exit_feedback_question)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    question.options.forEach { o ->
                        FilterChip(selected = chosen == o.id, onClick = { chosen = o.id }, label = { Text(stringResource(reasonLabel(o.id))) })
                    }
                }
                if (h.form.note == FieldMode.OPTIONAL) {
                    OutlinedTextField(
                        value = note, onValueChange = { note = it.take(500) }, modifier = Modifier.fillMaxWidth(),
                        label = { Text(stringResource(R.string.lifecycle_prompt_note_hint)) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = chosen != null, onClick = {
                chosen?.let { h.answer(Answer(chips = listOf(it), note = note.trim().ifBlank { null })) }
                ExitFeedback.finished(h)
            }) { Text(stringResource(R.string.lifecycle_prompt_send)) }
        },
        dismissButton = {
            Column {
                TextButton(onClick = { h.dismiss(); ExitFeedback.finished(h) }) { Text(stringResource(R.string.lifecycle_prompt_not_now)) }
                TextButton(onClick = { h.dontAskAgain(); ExitFeedback.finished(h) }) { Text(stringResource(R.string.lifecycle_prompt_never)) }
            }
        },
    )
}

/** String resource for an option id of [ExitFeedback.NOT_WORKING_REASONS]. */
internal fun reasonLabel(id: String): Int = when (id) {
    "transcription" -> R.string.exit_chip_transcription
    "lost_recording" -> R.string.lifecycle_chip_lost
    "too_slow" -> R.string.lifecycle_chip_slow
    "language" -> R.string.lifecycle_chip_language
    "missing_feature" -> R.string.exit_chip_missing
    else -> R.string.lifecycle_chip_other
}
