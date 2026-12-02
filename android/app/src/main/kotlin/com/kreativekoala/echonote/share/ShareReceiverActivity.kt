package com.kreativekoala.echonote.share

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.kreativekoala.echonote.MainActivity
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.ui.theme.EchoNoteTheme
import dagger.hilt.android.AndroidEntryPoint

/**
 * The "Share > ClearVoice" door. Receives audio (a WhatsApp voice note is Ogg Opus behind a content:// URI), copies it in,
 * and hands the person to the normal app: the player for one file, the list for several. It only shows itself while it
 * works or when something failed. It asks for no permission: the sender grants read access to the shared URI.
 */
@AndroidEntryPoint
class ShareReceiverActivity : AppCompatActivity() {

    private val viewModel: ShareReceiverViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val uris = sharedUris(intent)
        val source = ShareSource.detect(uris.firstOrNull()?.authority, callerPackage())
        viewModel.start(uris, source)

        setContent {
            EchoNoteTheme {
                val state by viewModel.state.collectAsState()
                LaunchedEffect(state) {
                    if (state is ShareState.Done) openApp((state as ShareState.Done).ids)
                }
                ShareScreen(
                    state = state,
                    onRetry = viewModel::retry,
                    onContinue = { openApp(viewModel.continueWithImported()) },
                    onClose = { finish() }
                )
            }
        }
    }

    private fun callerPackage(): String? =
        if (Build.VERSION.SDK_INT >= 22) referrer?.takeIf { it.scheme == "android-app" }?.host else null

    /** One id opens the player; several (or none left) open the list, with a note saying how many arrived. */
    private fun openApp(ids: List<String>) {
        if (ids.size > 1) Toast.makeText(this, getString(R.string.share_added_many, ids.size), Toast.LENGTH_LONG).show()
        val launch = Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (ids.size == 1) launch.putExtra(MainActivity.EXTRA_OPEN_RECORDING_ID, ids.first())
        else launch.putExtra(MainActivity.EXTRA_OPEN_LIST, true)
        startActivity(launch)
        finish()
    }

    companion object {
        /** Every URI the share carries: EXTRA_STREAM (one or a list), then ClipData as a fallback some senders use only. */
        fun sharedUris(intent: Intent): List<Uri> {
            val out = LinkedHashSet<Uri>()
            when (intent.action) {
                Intent.ACTION_SEND -> intent.streamExtra()?.let { out += it }
                Intent.ACTION_SEND_MULTIPLE -> out += intent.streamListExtra()
            }
            if (out.isEmpty()) {
                intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { out += it } }
            }
            return out.filter { it.scheme == "content" || it.scheme == "file" }.toList()
        }

        @Suppress("DEPRECATION")
        private fun Intent.streamExtra(): Uri? =
            if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableExtra(Intent.EXTRA_STREAM)

        @Suppress("DEPRECATION")
        private fun Intent.streamListExtra(): List<Uri> =
            (if (Build.VERSION.SDK_INT >= 33) getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            else getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)) ?: emptyList()
    }
}

@Composable
private fun ShareScreen(state: ShareState, onRetry: () -> Unit, onContinue: () -> Unit, onClose: () -> Unit) {
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            when (state) {
                is ShareState.Failed -> {
                    Text(
                        text = stringResource(state.failure.message),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.widthIn(max = 360.dp)
                    )
                    if (state.imported.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = stringResource(R.string.share_partial, state.imported.size, state.failedCount),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                    Spacer(Modifier.height(24.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(onClick = onRetry, shape = RoundedCornerShape(12.dp)) { Text(stringResource(R.string.share_retry)) }
                        if (state.imported.isNotEmpty()) {
                            TextButton(onClick = onContinue) { Text(stringResource(R.string.share_continue)) }
                        } else {
                            TextButton(onClick = onClose) { Text(stringResource(R.string.share_close)) }
                        }
                    }
                }
                else -> {
                    CircularProgressIndicator()
                    Spacer(Modifier.height(16.dp))
                    Text(
                        text = stringResource(R.string.share_preparing),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onBackground,
                        textAlign = TextAlign.Center
                    )
                }
            }
        }
    }
}
