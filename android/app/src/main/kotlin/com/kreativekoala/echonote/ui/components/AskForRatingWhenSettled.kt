package com.kreativekoala.echonote.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.kreativekoala.enjoy.Enjoy
import com.kreativekoala.ratingkit.RatingKit
import kotlinx.coroutines.delay

const val RATING_ASK_DELAY_MS = 1_500L

/** Where "Enjoying ClearVoice?" was offered (sent with every answer and event). */
const val ENJOY_PLACEMENT_LIST = "recordings_list"
const val ENJOY_PLACEMENT_TRANSCRIPT = "transcript"

/**
 * About 1.5 s after this screen is in front of the user and [ready], asks for a Play review if a finished transcript is
 * waiting (RatingKit.recordSuccess in the view models) and the policy agrees. [successes] restarts the wait when a
 * transcript finishes while the screen is already up. Does nothing when no success is waiting, so it is never a launch
 * prompt. Never put it on the recording screen.
 *
 * Then, at the same calm moment, "Enjoying ClearVoice?" (RatingKit-Android :enjoy) at [enjoyPlacement] when [enjoyReady].
 * The library decides: after any finished action this session (a saved recording or a finished transcript), from the first
 * one, at most once per session, and never in a session where the review flow was requested or the WhatsNew card showed.
 * Feedback only: the answer never decides whether Play's review card shows. Never after a real failure in this process
 * (FailureReporter.failedThisProcess): no rating prompt after an error.
 */
@Composable
fun AskForRatingWhenSettled(successes: Int, ready: Boolean = true, enjoyPlacement: String, enjoyReady: Boolean = true) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    if (!ready) return
    LaunchedEffect(activity, successes, enjoyReady) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(RATING_ASK_DELAY_MS)
            RatingKit.askIfPending(activity)
            if (offerEnjoy(enjoyReady)) Enjoy.maybeShow(activity, enjoyPlacement)
        }
    }
}

/** "Enjoying ClearVoice?" is offered only when the screen is calm and no real failure happened in this process. */
internal fun offerEnjoy(enjoyReady: Boolean): Boolean =
    enjoyReady && !com.kreativekoala.echonote.diagnostics.FailureReporter.failedThisProcess
