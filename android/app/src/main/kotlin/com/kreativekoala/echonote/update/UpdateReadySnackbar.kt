package com.kreativekoala.echonote.update

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kreativekoala.echonote.R

/** "Update ready / Restart" bar shown once a flexible update has downloaded. Sits above the bottom tab bar. */
@Composable
fun UpdateReadySnackbar(visible: Boolean, onRestart: () -> Unit, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val host = remember { SnackbarHostState() }
    val message = stringResource(R.string.update_ready)
    val action = stringResource(R.string.update_restart)
    LaunchedEffect(visible) {
        if (!visible) {
            host.currentSnackbarData?.dismiss()
            return@LaunchedEffect
        }
        when (host.showSnackbar(message, action, withDismissAction = true, duration = SnackbarDuration.Indefinite)) {
            SnackbarResult.ActionPerformed -> onRestart()
            SnackbarResult.Dismissed -> onDismiss()
        }
    }
    Box(modifier.navigationBarsPadding().padding(bottom = 80.dp), contentAlignment = Alignment.BottomCenter) {
        SnackbarHost(host)
    }
}
