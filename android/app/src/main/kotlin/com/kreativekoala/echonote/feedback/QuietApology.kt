package com.kreativekoala.echonote.feedback

import android.content.Context
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.lifecycle.LifecycleState
import com.kreativekoala.usersignal.LifecycleEvent
import java.io.File

/**
 * One-time "Sorry about the empty transcripts" notice (owner-approved text, 1.15.19), for installs that hit an empty
 * transcription before the quiet-audio fix. Decided once, on the first open of this version, from what the phone already has:
 *
 * - the usage record's last error was a transcription failure ("tx_run"; only kept while the optional usage record is on), or
 * - the failure reporter's 24-hour send history holds an empty transcription result ("transcription.run|empty_result").
 *
 * Never for a new install (first install time equals the update time) and never again after it was shown or the decision made.
 * Outcomes are counted with the existing id-free pulse counters ([RatingCounters.count]): shown, try_again, closed. No new data.
 */
object QuietApology {
    const val TRIGGER = "apology_quiet"
    const val TRIGGER_TRY_AGAIN = "apology_quiet_try_again"
    const val PREFS = "quiet_apology_v1"
    private const val KEY_DECIDED = "decided"
    private const val KEY_PENDING = "pending"

    /** Fingerprint the reporter's limiter stores for an empty transcription result (see ReportLimiter.allow). */
    internal val EMPTY_RESULT_FINGERPRINT = "transcription.run|empty_result".hashCode()

    /** Minimal store so the rules can be tested without Android. */
    interface Store {
        fun get(key: String): Boolean
        fun put(key: String, value: Boolean)
    }

    /** Did the reporter's history (lines "at,flow,fingerprint") record an empty transcription result? */
    fun historyHasEmptyResult(history: String?): Boolean = history.orEmpty().lineSequence().any { line ->
        val parts = line.split(',')
        parts.size == 3 && parts[1] == "transcription.run" && parts[2].toIntOrNull() == EMPTY_RESULT_FINGERPRINT
    }

    /** Should this install get the notice? [installedBeforeUpdate] is false for a fresh install of this version. */
    fun eligible(installedBeforeUpdate: Boolean, lastLifecycleError: String?, reporterHistory: String?): Boolean =
        installedBeforeUpdate && (lastLifecycleError == "tx_run" || historyHasEmptyResult(reporterHistory))

    /** Decides once (the first call ever); later calls change nothing. */
    fun decideOnce(store: Store, eligible: () -> Boolean) {
        if (store.get(KEY_DECIDED)) return
        store.put(KEY_PENDING, try { eligible() } catch (_: Throwable) { false })
        store.put(KEY_DECIDED, true)
    }

    fun shouldShow(store: Store): Boolean = store.get(KEY_DECIDED) && store.get(KEY_PENDING)

    /** On screen: from here on it never comes back, whatever the person taps (or if the app is killed). */
    fun markShown(store: Store) {
        store.put(KEY_PENDING, false)
        RatingCounters.count(TRIGGER, LifecycleEvent.SHOWN)
    }

    fun onTryAgain() = RatingCounters.count(TRIGGER_TRY_AGAIN, LifecycleEvent.ANSWERED)

    fun onClose() = RatingCounters.count(TRIGGER, LifecycleEvent.DISMISSED)

    fun store(context: Context): Store {
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return object : Store {
            override fun get(key: String) = p.getBoolean(key, false)
            override fun put(key: String, value: Boolean) { p.edit().putBoolean(key, value).apply() }
        }
    }

    /** Call from the main Activity on a fresh launch, before the UI reads [shouldShow]. Cheap: two small files, once ever. */
    fun onColdStart(context: Context) {
        val c = context.applicationContext
        decideOnce(store(c)) {
            val info = c.packageManager.getPackageInfo(c.packageName, 0)
            val installedBefore = info.firstInstallTime in 1 until info.lastUpdateTime
            val lastError = File(c.noBackupFilesDir, "lifecycle_v1.json").takeIf { it.isFile }?.readText()
                ?.let { LifecycleState.fromJson(it)?.lastError }
            val history = c.getSharedPreferences("failure_reporter", Context.MODE_PRIVATE).getString("sent_history", null)
            eligible(installedBefore, lastError, history)
        }
    }
}

/** The notice itself, once. [onTryAgain] opens the most recent recording (or the list). */
@Composable
fun QuietApologyHost(onTryAgain: () -> Unit) {
    val context = LocalContext.current
    val store = remember { QuietApology.store(context) }
    var visible by remember { mutableStateOf(QuietApology.shouldShow(store)) }
    if (!visible) return
    LaunchedEffect(Unit) { QuietApology.markShown(store) }
    AlertDialog(
        onDismissRequest = { QuietApology.onClose(); visible = false },
        title = { Text(stringResource(R.string.quiet_apology_title)) },
        text = { Text(stringResource(R.string.quiet_apology_body)) },
        confirmButton = {
            TextButton(onClick = { QuietApology.onTryAgain(); visible = false; onTryAgain() }) {
                Text(stringResource(R.string.quiet_apology_try_again))
            }
        },
        dismissButton = {
            TextButton(onClick = { QuietApology.onClose(); visible = false }) { Text(stringResource(R.string.quiet_apology_close)) }
        },
    )
}
