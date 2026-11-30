package com.kreativekoala.echonote.measurement

import android.content.Context
import com.android.installreferrer.api.InstallReferrerClient
import com.android.installreferrer.api.InstallReferrerStateListener

/**
 * The Google Play Install Referrer API (library `com.android.installreferrer`). It binds to the Play Store app on the phone
 * and returns the `referrer` value Play recorded for this install. Used only by [ReferrerCollector], once, and only when both
 * remote flags are on. Every failure is an answer with ok = false (tried again on the next launch).
 */
class PlayReferrerSource(private val context: Context) : ReferrerSource {
    override fun read(onAnswer: (ReferrerAnswer) -> Unit) {
        try {
            val client = InstallReferrerClient.newBuilder(context).build()
            client.startConnection(object : InstallReferrerStateListener {
                override fun onInstallReferrerSetupFinished(responseCode: Int) {
                    val answer = try {
                        if (responseCode == InstallReferrerClient.InstallReferrerResponse.OK) ReferrerAnswer(true, client.installReferrer.installReferrer)
                        else ReferrerAnswer(false, null)
                    } catch (_: Throwable) { ReferrerAnswer(false, null) }
                    try { client.endConnection() } catch (_: Throwable) { }
                    try { onAnswer(answer) } catch (_: Throwable) { }
                }
                override fun onInstallReferrerServiceDisconnected() {}
            })
        } catch (_: Throwable) { try { onAnswer(ReferrerAnswer(false, null)) } catch (_: Throwable) { } }
    }
}
