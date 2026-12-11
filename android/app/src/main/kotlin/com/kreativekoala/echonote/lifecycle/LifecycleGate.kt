package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.measurement.KeyValueStore
import java.net.URI

/**
 * The single place that decides whether any lifecycle code may run or send. ALL of these must hold:
 *  - an https endpoint and a key are compiled into the build (both blank in the default build),
 *  - a switch is on: the remote flag `lifecycle_capture` from app-flags.json (the same file and the same fetch as the language
 *    funnel, so no extra request), else the build default (OFF unless the build was made with `-PlifecycleDefault=true`),
 *  - it is not a debug build (unless that build default was switched on on purpose) and not a test lab or monkey run,
 *  - the person said Allow to the current wording ([LifecycleConsent]).
 *
 * Nothing in this package sends, schedules or stores anything while [active] is false.
 */
object LifecycleGate {
    /** Key of the remote switch in app-flags.json. */
    const val FLAG = "lifecycle_capture"

    /** Where [com.kreativekoala.echonote.measurement.AppFlags] keeps the fetched value (its own naming: `flag_<key>`). */
    const val FLAG_PREF_KEY = "flag_$FLAG"

    /** `https://host[:port][/path]` without trailing slash, or null. http is accepted for localhost only (tests). */
    fun baseUrl(raw: String): String? {
        val b = raw.trim().trimEnd('/')
        if (b.isEmpty()) return null
        val uri = try { URI(b) } catch (_: Exception) { return null }
        val host = uri.host ?: return null
        val local = host == "localhost" || host == "127.0.0.1"
        if (uri.scheme != "https" && !(uri.scheme == "http" && local)) return null
        return b
    }

    /** The switch part only: would the feature run if the person had agreed? Decides whether the consent screens exist at all. */
    fun featureOn(
        baseUrl: String,
        appKey: String,
        debugBuild: Boolean,
        testEnvironment: Boolean,
        remote: Boolean?,
        buildDefault: Boolean,
    ): Boolean {
        if (baseUrl(baseUrl) == null || appKey.isBlank()) return false
        if (testEnvironment) return false
        // A debug build joins the production cohort only when it was built for that on purpose.
        if (debugBuild && !buildDefault) return false
        return remote ?: buildDefault
    }

    fun active(featureOn: Boolean, consent: ConsentChoice): Boolean = featureOn && consent == ConsentChoice.GRANTED

    /** Value stored by AppFlags for [FLAG]: "1" on, "0" off, anything else (never fetched) null. */
    fun remoteValue(stored: String?): Boolean? = when (stored) { "1" -> true; "0" -> false; else -> null }
}

enum class ConsentChoice { UNSET, GRANTED, DECLINED }

/**
 * The person's answer to the one question that names the data. Its own store, separate from the voice-contribution consent
 * (a different purpose: that one is about audio for model training). Bump [VERSION] when the wording changes materially:
 * an answer given under an older version counts as unanswered and the question is asked again.
 */
class LifecycleConsent(private val store: KeyValueStore) {
    fun choice(): ConsentChoice {
        val v = store.getString(KEY_VERSION)?.toIntOrNull() ?: return ConsentChoice.UNSET
        if (v != VERSION) return ConsentChoice.UNSET
        return when (store.getString(KEY_CHOICE)) {
            "granted" -> ConsentChoice.GRANTED
            "declined" -> ConsentChoice.DECLINED
            else -> ConsentChoice.UNSET
        }
    }

    fun grant() = put("granted")

    /** "No thanks" and switching the Settings row off are the same thing: nothing is sent, nothing is asked again. */
    fun decline() = put("declined")

    private fun put(value: String) {
        store.putString(KEY_VERSION, VERSION.toString())
        store.putString(KEY_CHOICE, value)
    }

    companion object {
        const val VERSION = 1
        private const val KEY_VERSION = "consent_version"
        private const val KEY_CHOICE = "consent_choice"
    }
}

object ConsentAsk {
    /**
     * Show the question when the feature is on, nothing was answered, this is not the person's very first open, and the
     * voice-contribution screen was not shown in this same session (two consent questions in one go is one too many).
     */
    fun shouldAsk(featureOn: Boolean, choice: ConsentChoice, openCount: Int, voiceConsentShownThisSession: Boolean): Boolean =
        featureOn && choice == ConsentChoice.UNSET && openCount >= 2 && !voiceConsentShownThisSession
}
