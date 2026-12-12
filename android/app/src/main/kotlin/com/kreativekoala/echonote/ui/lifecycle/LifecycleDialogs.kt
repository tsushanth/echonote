package com.kreativekoala.echonote.ui.lifecycle

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.lifecycle.DeleteOutcome
import com.kreativekoala.echonote.lifecycle.NoticeKind
import com.kreativekoala.echonote.lifecycle.LifecycleReporter
import com.kreativekoala.echonote.lifecycle.PromptRequest
import com.kreativekoala.echonote.lifecycle.RiskPromptPayload

/**
 * Everything the optional usage-information feature shows on the main screens: the one-time notice, and the one short question
 * after a real problem. Draws nothing while the feature is off (the default). It is placed on the list screens only, so it never
 * covers a recording or a playing recording. The notice is a small dismissible card, not a dialog: it blocks nothing.
 */
@Composable
fun LifecycleDialogsHost(blocked: Boolean) {
    if (blocked) return
    val ui by LifecycleReporter.ui.collectAsState()
    val request by LifecycleReporter.prompt.collectAsState()
    if (!ui.featureOn) return
    // The notice that is on screen is remembered here, so that marking it "seen" (which makes ui.notice NONE) does not remove it.
    var visible by remember { mutableStateOf(NoticeKind.NONE) }
    var closed by remember { mutableStateOf(false) }
    LaunchedEffect(ui.notice) {
        if (ui.notice != NoticeKind.NONE && visible == NoticeKind.NONE && !closed) {
            visible = ui.notice
            LifecycleReporter.noticeShown(ui.notice)
        }
    }
    if (visible != NoticeKind.NONE) {
        Box(Modifier.fillMaxSize()) {
            NoticeCard(
                kind = visible,
                onAllow = { LifecycleReporter.grantConsent(); visible = NoticeKind.NONE; closed = true },
                onNotNow = { LifecycleReporter.declineConsent(); visible = NoticeKind.NONE; closed = true },
                onOk = { visible = NoticeKind.NONE; closed = true },
                modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 88.dp),
            )
        }
        return
    }
    request?.let { QuestionDialog(it) }
}

/** INFO: one OK button. ASK: Allow and Not now, equally weighted; nothing is sent until Allow. */
@Composable
private fun NoticeCard(kind: NoticeKind, onAllow: () -> Unit, onNotNow: () -> Unit, onOk: () -> Unit, modifier: Modifier) {
    Surface(modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, tonalElevation = 6.dp, shadowElevation = 6.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.lifecycle_notice_title), style = MaterialTheme.typography.titleMedium)
            Column(Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState())) {
                Text(
                    stringResource(if (kind == NoticeKind.ASK) R.string.lifecycle_notice_body_ask else R.string.lifecycle_notice_body_info),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (kind == NoticeKind.ASK) {
                    TextButton(onClick = onNotNow) { Text(stringResource(R.string.lifecycle_prompt_not_now)) }
                    TextButton(onClick = onAllow) { Text(stringResource(R.string.lifecycle_consent_allow)) }
                } else {
                    TextButton(onClick = onOk) { Text(stringResource(R.string.lifecycle_notice_ok)) }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuestionDialog(request: PromptRequest) {
    var chosen by remember(request) { mutableStateOf<String?>(null) }
    var note by remember(request) { mutableStateOf("") }
    LaunchedEffect(request) { LifecycleReporter.promptShown(request) }
    AlertDialog(
        onDismissRequest = { LifecycleReporter.promptDismissed(request) },
        title = { Text(stringResource(R.string.lifecycle_prompt_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(if (request.kind.isReturn) R.string.lifecycle_prompt_q_return else R.string.lifecycle_prompt_q_failure))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    request.kind.chips.forEach { id ->
                        FilterChip(selected = chosen == id, onClick = { chosen = id }, label = { Text(stringResource(chipLabel(id))) })
                    }
                }
                OutlinedTextField(
                    value = note, onValueChange = { note = it.take(RiskPromptPayload.MAX_NOTE) }, modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.lifecycle_prompt_note_hint)) },
                )
            }
        },
        confirmButton = {
            TextButton(enabled = chosen != null, onClick = { chosen?.let { LifecycleReporter.promptAnswered(request, it, note) } }) {
                Text(stringResource(R.string.lifecycle_prompt_send))
            }
        },
        dismissButton = {
            Column {
                TextButton(onClick = { LifecycleReporter.promptDismissed(request) }) { Text(stringResource(R.string.lifecycle_prompt_not_now)) }
                TextButton(onClick = { LifecycleReporter.promptNever(request) }) { Text(stringResource(R.string.lifecycle_prompt_never)) }
            }
        },
    )
}

private fun chipLabel(id: String): Int = when (id) {
    "lost_recording" -> R.string.lifecycle_chip_lost
    "too_slow" -> R.string.lifecycle_chip_slow
    "language" -> R.string.lifecycle_chip_language
    "not_working" -> R.string.lifecycle_chip_not_working
    "other_app" -> R.string.lifecycle_chip_other_app
    "not_needed" -> R.string.lifecycle_chip_not_needed
    else -> R.string.lifecycle_chip_other
}

/** Tells the usage record which screen the person is on (a fixed list of ids; nothing else leaves the phone). */
@Composable
fun LifecycleScreenEffect(route: String?, recording: Boolean, playback: Boolean) {
    val screen = when {
        recording -> "recording" // i18n-ok: id, not UI text
        playback -> "playback" // i18n-ok: id, not UI text
        else -> route
    }
    LaunchedEffect(screen) { LifecycleReporter.onScreen(screen) }
}

/** The Settings switch for the same choice. Not shown at all while the feature is off (the default). */
@Composable
fun LifecycleSettingRow() {
    val ui by LifecycleReporter.ui.collectAsState()
    if (!ui.featureOn) return
    val granted = ui.switchOn
    fun set(on: Boolean) { if (on) LifecycleReporter.grantConsent() else LifecycleReporter.declineConsent() }
    HorizontalDivider(modifier = Modifier.padding(start = 56.dp))
    Row(
        modifier = Modifier.fillMaxWidth().clickable { set(!granted) }.padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.lifecycle_setting_title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.lifecycle_setting_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(checked = granted, onCheckedChange = { set(it) })
    }
    if (granted) LifecycleDeleteSection()
}

/**
 * "Delete my usage data": the install id (selectable, to copy or email us), a button, and a confirm step. On confirm the server deletes
 * everything held for that id and capture switches off on this phone (the switch above turns off with it). A failure changes nothing.
 * Shown only while capture is on, so it is hidden while the feature is off.
 */
@Composable
private fun LifecycleDeleteSection() {
    val installId by LifecycleReporter.installId.collectAsState()
    val id = installId ?: return
    var confirm by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 8.dp)) {
        Text(stringResource(R.string.lifecycle_delete_subtitle), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer {
            Text(stringResource(R.string.lifecycle_delete_id, id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { confirm = true }) { Text(stringResource(R.string.lifecycle_delete_title), color = MaterialTheme.colorScheme.error) }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { if (!busy) confirm = false },
            title = { Text(stringResource(R.string.lifecycle_delete_confirm_title)) },
            text = { SelectionContainer { Text(stringResource(R.string.lifecycle_delete_confirm_body, id)) } },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    busy = true
                    val app = context.applicationContext
                    // The result comes back on the lifecycle thread; the toast is posted to the main thread, not drawn from composition.
                    LifecycleReporter.deleteMyData { out ->
                        val msg = if (out == DeleteOutcome.DELETED) R.string.lifecycle_delete_done else R.string.lifecycle_delete_failed
                        Handler(Looper.getMainLooper()).post { Toast.makeText(app, app.getString(msg), Toast.LENGTH_LONG).show() }
                        busy = false
                        confirm = false
                    }
                }) { Text(stringResource(R.string.lifecycle_delete_confirm_ok)) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirm = false }) { Text(stringResource(R.string.lifecycle_delete_cancel)) } },
        )
    }
}
