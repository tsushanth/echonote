package com.kreativekoala.echonote.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.kreativekoala.ratingkit.RatingKit
import kotlinx.coroutines.delay

const val RATING_ASK_DELAY_MS = 1_500L

/**
 * About 1.5 s after this screen is in front of the user and [ready], asks for a Play review if a finished transcript is
 * waiting (RatingKit.recordSuccess in the view models) and the policy agrees. [successes] restarts the wait when a
 * transcript finishes while the screen is already up. Does nothing when no success is waiting, so it is never a launch
 * prompt. Never put it on the recording screen.
 */
@Composable
fun AskForRatingWhenSettled(successes: Int, ready: Boolean = true) {
    val activity = LocalContext.current as? ComponentActivity ?: return
    if (!ready) return
    LaunchedEffect(activity, successes) {
        activity.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(RATING_ASK_DELAY_MS)
            RatingKit.askIfPending(activity)
        }
    }
}
