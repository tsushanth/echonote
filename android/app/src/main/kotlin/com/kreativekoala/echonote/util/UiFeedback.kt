package com.kreativekoala.echonote.util

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.annotation.StringRes
import com.kreativekoala.echonote.R
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason

/**
 * The one place a tap that could not do its job says so (unresponsive-tap audit 2026-12-29): every tap navigates, changes what is
 * on screen, shows progress, or shows a message from here. Safe to call from any thread.
 */
object UiFeedback {
    /** Test hook: the last message shown (string resource id). */
    @Volatile var lastShown: Int? = null
        private set

    /** How a message reaches the screen; tests swap it (plain JVM tests have no Toast). */
    @Volatile var sink: (Context, Int) -> Unit = ::toast

    fun show(context: Context, @StringRes res: Int) {
        lastShown = res
        sink(context, res)
    }

    /** How an unexpected failure reaches the failure reporter; tests swap it. */
    @Volatile var report: (ReportFlow, Throwable?, ReportReason) -> Unit = { flow, t, reason -> FailureReporter.failure(flow, t, reason) }

    /** [show] for a failure the app did not expect: also reported (flow + reason code only, never content). */
    fun failure(context: Context, @StringRes res: Int, flow: ReportFlow, reason: ReportReason, t: Throwable? = null) {
        show(context, res)
        try { report(flow, t, reason) } catch (_: Throwable) {}
    }

    private fun toast(context: Context, @StringRes res: Int) {
        val app = context.applicationContext ?: context
        val toast = Runnable { Toast.makeText(app, res, Toast.LENGTH_LONG).show() }
        if (Looper.myLooper() == Looper.getMainLooper()) toast.run() else Handler(Looper.getMainLooper()).post(toast)
    }

    /** Starts [intent]; with no app to handle it (no browser, no email app) shows [failRes] instead of crashing. */
    fun startActivity(context: Context, intent: Intent, @StringRes failRes: Int = R.string.feedback_no_app): Boolean =
        try {
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            show(context, failRes); false
        } catch (_: SecurityException) {
            show(context, failRes); false
        }
}
