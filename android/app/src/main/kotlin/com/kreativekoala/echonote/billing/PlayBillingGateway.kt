package com.kreativekoala.echonote.billing

import android.content.Context
import android.util.Log
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.queryPurchasesAsync
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Real Play Billing client, used read-only: connect, list existing subscriptions, disconnect.
 * It never launches a purchase flow, never acknowledges anything and sends nothing to our own servers
 * (Play Billing talks to Google Play, not to us).
 *
 * A slow or briefly unreachable Play Store (connect timeout, service disconnected, network error) is retried
 * [MAX_ATTEMPTS] times with a growing pause, and only the final failure is reported. When every try fails the caller
 * ([EntitlementRepository]) keeps the last known answer, so a subscriber is not treated as free.
 */
class PlayBillingGateway(private val context: Context) : BillingGateway {

    private sealed interface Attempt
    private class Answered(val result: BillingQueryResult) : Attempt

    /** One failed try: what to return and report if it is the last one, and whether trying again can help. */
    private class Failure(
        val reason: String,
        val report: ReportReason?,
        val code: Int? = null,
        val error: Throwable? = null,
        val transient: Boolean,
    ) : Attempt

    override suspend fun queryActiveSubscriptions(): BillingQueryResult {
        var attempt = 1
        while (true) {
            val failure = when (val outcome = attemptOnce()) {
                is Answered -> return outcome.result
                is Failure -> outcome
            }
            if (!failure.transient || attempt >= MAX_ATTEMPTS) {
                return unavailable(failure.reason, failure.report, failure.code, failure.error)
            }
            Log.i(TAG, "billing ${failure.reason} on try $attempt, retrying")
            delay(RETRY_BASE_DELAY_MS shl (attempt - 1))
            attempt++
        }
    }

    private suspend fun attemptOnce(): Attempt {
        val client = BillingClient.newBuilder(context.applicationContext)
            // Play requires a listener and the pending-purchases declaration; neither is used: no purchase flow exists.
            .setListener { _, _ -> }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
            .build()
        try {
            val connected = CompletableDeferred<BillingResult>()
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    connected.complete(result)
                }

                override fun onBillingServiceDisconnected() {
                    connected.complete(
                        BillingResult.newBuilder()
                            .setResponseCode(BillingClient.BillingResponseCode.SERVICE_DISCONNECTED)
                            .build()
                    )
                }
            })
            val setup = withTimeoutOrNull(CONNECT_TIMEOUT_MS) { connected.await() }
                ?: return Failure("connect_timeout", report = ReportReason.CONNECT_TIMEOUT, transient = true)
            if (setup.responseCode != BillingClient.BillingResponseCode.OK) {
                return Failure(
                    "setup_${setup.responseCode}",
                    report = ReportReason.SETUP_FAILED.takeIf { BillingFailurePolicy.shouldReport(setup.responseCode) },
                    code = setup.responseCode,
                    transient = setup.responseCode in TRANSIENT_CODES
                )
            }
            val result = withTimeoutOrNull(QUERY_TIMEOUT_MS) {
                client.queryPurchasesAsync(
                    QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()
                )
            } ?: return Failure("query_timeout", report = ReportReason.QUERY_TIMEOUT, transient = true)
            val queryCode = result.billingResult.responseCode
            if (queryCode != BillingClient.BillingResponseCode.OK) {
                return Failure(
                    "query_$queryCode",
                    report = ReportReason.QUERY_FAILED.takeIf { BillingFailurePolicy.shouldReport(queryCode) },
                    code = queryCode,
                    transient = queryCode in TRANSIENT_CODES
                )
            }
            val active = result.purchasesList
                .filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
                .flatMap { it.products }
                .toSet()
            return Answered(BillingQueryResult.Ok(active))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "billing query failed", e)
            return Failure("exception", report = ReportReason.EXCEPTION, error = e, transient = false)
        } finally {
            try { client.endConnection() } catch (_: Exception) { }
        }
    }

    /** The answer for the caller, plus a failure report when [report] is set (null = an expected condition). */
    private fun unavailable(
        reason: String,
        report: ReportReason?,
        code: Int? = null,
        error: Throwable? = null
    ): BillingQueryResult.Unavailable {
        if (report != null) {
            val context = if (code != null) mapOf("code" to code.toString()) else emptyMap()
            FailureReporter.failure(ReportFlow.BILLING_ENTITLEMENT, error, report, context)
        }
        return BillingQueryResult.Unavailable(reason)
    }

    internal companion object {
        const val TAG = "PlayBillingGateway"
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val QUERY_TIMEOUT_MS = 10_000L
        /** Tries per check; pauses between them are 2 s, then 4 s. */
        const val MAX_ATTEMPTS = 3
        const val RETRY_BASE_DELAY_MS = 2_000L
        /** Play answers that usually clear up on their own a moment later. */
        val TRANSIENT_CODES = setOf(
            BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
            BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
            BillingClient.BillingResponseCode.NETWORK_ERROR,
            BillingClient.BillingResponseCode.ERROR,
        )
    }
}
