package com.kreativekoala.echonote.lifecycle

import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneOffset

/** Device facts attached to the heartbeat. Country is the phone's locale region, not a location. */
data class DeviceFacts(
    val appVersion: String,
    val versionCode: Int,
    val osSdk: Int,
    val model: String,
    val country: String?,
    val lang: String?,
    /** UTC epoch day of PackageInfo.firstInstallTime, or null. Day precision only. */
    val installedDay: Long?,
    /** RatingKit DeviceTags (robot filtering, owner 2026-12-25): sent as top-level keys the body does not already have. */
    val tags: Map<String, Any?> = emptyMap(),
)

object HeartbeatPayload {
    /** The app id the server's allow-list knows. Registered server-side only when the flag is switched on. */
    const val APP = "clearvoice"

    /** What the person agreed to. Lets the server tell cohorts apart if the wording ever changes. */
    const val BASIS = "opt_in_v1"

    /** Every key the heartbeat can carry. A unit test pins this list: adding a field is a deliberate, reviewed change. */
    val KEYS: Set<String> = setOf(
        "app", "iid", "ver", "vc", "os", "model", "sessions", "basis", "country", "lang", "installed_day", "last_screen", "last_error",
    )

    /** The body of POST {base}/v1/heartbeat. Short keys, fixed vocabulary, well under 400 bytes. */
    fun build(state: LifecycleState, facts: DeviceFacts): String {
        val o = JSONObject()
            .put("app", APP).put("iid", state.installId)
            .put("ver", facts.appVersion.take(32)).put("vc", facts.versionCode).put("os", facts.osSdk)
            .put("model", facts.model.take(48)).put("sessions", state.sessions).put("basis", BASIS)
        facts.country?.takeIf { it.length == 2 }?.let { o.put("country", it.uppercase()) }
        facts.lang?.takeIf { it.length in 2..3 }?.let { o.put("lang", it.lowercase()) }
        facts.installedDay?.let { o.put("installed_day", Instant.ofEpochSecond(it * 86_400L).atZone(ZoneOffset.UTC).toLocalDate().toString()) }
        state.lastScreen?.let { o.put("last_screen", it) }
        state.lastError?.let { o.put("last_error", it) }
        for ((k, v) in facts.tags) if (!o.has(k)) o.put(k, v ?: org.json.JSONObject.NULL)
        return o.toString()
    }
}

/** The one network primitive. Replaceable so the tests prove what is (not) sent without a network. */
fun interface HttpPoster {
    /** POSTs [body] and returns the HTTP status code. Throws IOException on network failure. */
    fun post(url: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Int): Int
}

object UrlConnectionPoster : HttpPoster {
    override fun post(url: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Int): Int {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.connectTimeout = timeoutMs
            c.readTimeout = timeoutMs
            headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
            c.outputStream.use { it.write(body) }
            c.responseCode
        } finally {
            c.disconnect()
        }
    }
}

enum class SendOutcome {
    SENT,
    /** Network or server trouble (including 429 and 5xx): try again later. */
    RETRY_LATER,
    /** The server refused this body for good (400, 403, 413): trying again cannot help. */
    REJECTED,
    /** HTTP 410: the server says this install id was deleted. The caller switches capture off on the device. */
    DELETED,
}

/**
 * POST {baseUrl}/v1/heartbeat and /v1/signal with X-Report-Key. Never throws. Cannot be built for a blank key or a non-https
 * address, so a missing build setting is a no-op, not a request to nowhere.
 */
class LifecycleSender(baseUrl: String, private val appKey: String, private val poster: HttpPoster = UrlConnectionPoster) {
    private val base: String? = LifecycleGate.baseUrl(baseUrl)

    val configured: Boolean get() = base != null && appKey.isNotBlank()

    fun heartbeat(body: String): SendOutcome = post("/v1/heartbeat", body)

    fun signal(body: String): SendOutcome = post("/v1/signal", body)

    /** POST /v1/task: one [InstallSteps] row (ev = step) tied to the install id. */
    fun task(body: String): SendOutcome = post("/v1/task", body)

    /** POST /v1/delete: SENT means the server confirmed the deletion (2xx); anything else is a failure. */
    fun delete(body: String): SendOutcome = post("/v1/delete", body)

    private fun post(path: String, body: String): SendOutcome {
        val b = base ?: return SendOutcome.REJECTED
        if (appKey.isBlank()) return SendOutcome.REJECTED
        return try {
            val code = poster.post(
                b + path,
                mapOf("Content-Type" to "application/json; charset=utf-8", "X-Report-Key" to appKey),
                body.toByteArray(Charsets.UTF_8), 8_000,
            )
            when (code) {
                in 200..299 -> SendOutcome.SENT
                410 -> SendOutcome.DELETED
                400, 403, 413 -> SendOutcome.REJECTED
                else -> SendOutcome.RETRY_LATER
            }
        } catch (e: IOException) {
            SendOutcome.RETRY_LATER
        } catch (e: RuntimeException) {
            SendOutcome.RETRY_LATER
        }
    }
}
