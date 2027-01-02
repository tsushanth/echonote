package com.kreativekoala.echonote.util

import android.content.Context
import android.content.Intent
import android.net.Uri

/**
 * Plain links for the Settings "Rate ClearVoice" and "Send feedback" rows. These are user-initiated and
 * separate from the automatic prompt, which is owned by RatingKit alone.
 */
object StoreLinks {
    /** The release listing; the debug build has a different applicationId and no listing. */
    const val PLAY_PACKAGE = "com.kreativekoala.echonote"
    const val SUPPORT_EMAIL = "support@kreativekoala.llc"

    fun marketUrl(pkg: String = PLAY_PACKAGE) = "market://details?id=$pkg"
    fun webUrl(pkg: String = PLAY_PACKAGE) = "https://play.google.com/store/apps/details?id=$pkg"
    fun feedbackUrl() = "mailto:$SUPPORT_EMAIL?subject=ClearVoice%20Feedback"

    /** Candidate intents in the order they should be tried. */
    fun rateUrls(pkg: String = PLAY_PACKAGE) = listOf(marketUrl(pkg), webUrl(pkg))

    const val PLAY_STORE_APP = "com.android.vending"

    /**
     * The app a store link must open in, or null for any handler. market:// names the Play Store app: Samsung's Galaxy
     * Store also claims bare market:// links, so without it Android shows a Galaxy Store / Play chooser. The https page
     * (the fallback) stays open to any browser. Same pattern as RatingKit-Android and ReadAloud #415.
     */
    fun targetPackage(url: String): String? = if (url.startsWith("market://")) PLAY_STORE_APP else null

    /** [pkg]'s Play page: in the Play Store app, then in a browser. */
    fun storeIntents(pkg: String = PLAY_PACKAGE): List<Intent> = rateUrls(pkg).map { url ->
        Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply { targetPackage(url)?.let { setPackage(it) } }
    }

    fun openRateListing(context: Context): Boolean = openFirst(context, storeIntents())

    fun openFeedback(context: Context): Boolean =
        openFirst(context, listOf(Intent(Intent.ACTION_SENDTO, Uri.parse(feedbackUrl()))))

    private fun openFirst(context: Context, intents: List<Intent>): Boolean {
        for (intent in intents) {
            try {
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: Exception) { /* no handler for this scheme, try the next */ }
        }
        return false
    }
}
