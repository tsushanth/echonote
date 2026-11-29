package com.kreativekoala.echonote.service

import android.content.Context
import android.net.ConnectivityManager

/**
 * Answers "is there any network at all?" for the download engine's offline wait. It fails open: it says false only when the
 * system plainly reports no default network (airplane mode, between Wi-Fi and mobile data). A missing service, a thrown
 * exception, a VPN or a captive portal all count as online, so this can never hold a download back on a wrong guess.
 */
object ConnectivityProbe {
    fun isOnline(context: Context): Boolean = try {
        isOnline(context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
    } catch (_: Throwable) {
        true
    }

    internal fun isOnline(manager: ConnectivityManager?): Boolean = try {
        manager == null || manager.activeNetwork != null
    } catch (_: Throwable) {
        true
    }
}
