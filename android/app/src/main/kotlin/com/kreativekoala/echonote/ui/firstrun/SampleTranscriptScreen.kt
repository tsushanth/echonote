package com.kreativekoala.echonote.ui.firstrun

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.service.Funnel
import com.kreativekoala.echonote.ui.theme.EchoTheme
import com.kreativekoala.echonote.util.TimeFormatting

/** The bundled sample: fixed text in the app's resources, so it opens instantly and offline. Never stored as a recording. */
object SampleTranscript {
    /** Start of each line in ms, paired with its text resource. */
    val lines: List<Pair<Long, Int>> = listOf(
        0L to R.string.sample_line_1,
        3_000L to R.string.sample_line_2,
        9_000L to R.string.sample_line_3,
        14_000L to R.string.sample_line_4,
        18_000L to R.string.sample_line_5,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SampleTranscriptScreen(
    onBack: () -> Unit,
    onRecordOwn: () -> Unit,
) {
    LaunchedEffect(Unit) { Funnel.sampleOpened() }
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.sample_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp)
        ) {
            Text(
                text = stringResource(R.string.sample_note),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 8.dp)
            )
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Spacer(Modifier.height(4.dp))
                SampleTranscript.lines.forEach { (startMs, textRes) ->
                    Row {
                        Text(
                            text = TimeFormatting.formatDuration(startMs),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.width(52.dp).padding(top = 2.dp)
                        )
                        Text(
                            text = stringResource(textRes),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
            Button(
                onClick = {
                    Funnel.recordTapped("sample")
                    onRecordOwn()
                },
                colors = ButtonDefaults.buttonColors(containerColor = EchoTheme.colors.record, contentColor = Color.White),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp)
                    .height(52.dp)
            ) {
                Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sample_record_own))
            }
        }
    }
}
