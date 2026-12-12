package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.measurement.KeyValueStore
import java.net.URI

/**
 * The single place that decides whether any lifecycle code may run or send. ALL of these must hold:
 *  - an https endpoint and a key are compiled into the build (both blank in the default build),
 *  - a switch is on: the remote flag `lifecycle_capture` from app-flags.json (the same file and the same fetch as the language
 *    funnel, so no extra request), else the build default (OFF unless the build was made with `-PlifecycleDefault=true`),
 *  - it is not a debug build (unless that build default was switched on on purpose) and not a test lab or monkey run,
 *  - consent is effective ([ConsentPolicy]): outside the EEA, UK and Switzerland the person has been shown the one-time notice and
 *    has not turned the Settings switch off; inside them (or when the country cannot be told) the person tapped Allow.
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

    /** [consentEffective] comes from [ConsentPolicy.effective]. */
    fun active(featureOn: Boolean, consentEffective: Boolean): Boolean = featureOn && consentEffective

    /** Value stored by AppFlags for [FLAG]: "1" on, "0" off, anything else (never fetched) null. */
    fun remoteValue(stored: String?): Boolean? = when (stored) { "1" -> true; "0" -> false; else -> null }
}

enum class ConsentChoice { UNSET, GRANTED, DECLINED }

/** What the one-time notice should be, if anything. */
enum class NoticeKind {
    NONE,
    /** Information only, dismissible: shown once; the daily record is on unless turned off in Settings. */
    INFO,
    /** Allow / Not now: the daily record stays off until Allow is tapped. */
    ASK,
}

/**
 * Countries where the daily record starts only after the person taps Allow: the EEA, the United Kingdom and Switzerland, plus
 * their dependent territories and the Crown dependencies (kept on the conservative side). Codes are ISO 3166-1 alpha-2.
 */
object RegionGate {
    val RESTRICTED: Set<String> = setOf(
        // EU member states
        "AT", "BE", "BG", "HR", "CY", "CZ", "DK", "EE", "FI", "FR", "DE", "GR", "HU", "IE", "IT", "LV", "LT", "LU", "MT", "NL",
        "PL", "PT", "RO", "SK", "SI", "ES", "SE",
        // EEA, UK, Switzerland
        "IS", "LI", "NO", "GB", "CH",
        // EU outermost regions and territories, UK-linked jurisdictions
        "GP", "MQ", "GF", "RE", "YT", "MF", "AX", "GI", "JE", "GG", "IM",
    )

    /**
     * True when any available country signal (phone region setting, SIM country, network country) is in [RESTRICTED], and also
     * when there is no usable signal at all: unknown fails closed to "treat as EEA". Known limit: a Wi-Fi-only tablet or a phone with
     * no SIM whose region setting is outside the list is treated as outside, even if it is physically inside.
     */
    fun restricted(signals: List<String?>): Boolean {
        val codes = signals.mapNotNull { it?.trim()?.uppercase()?.takeIf { c -> c.length == 2 && c.all { ch -> ch in 'A'..'Z' } } }
        if (codes.isEmpty()) return true
        return codes.any { it in RESTRICTED }
    }
}

/**
 * The person's answer, kept on the phone separately from the voice-data contribution consent (a different purpose). Two facts:
 * the choice (Allow or turned off), and whether the one-time notice was shown. Bump [VERSION] when the wording changes materially:
 * older answers then count as unanswered and the notice is shown again.
 */
class LifecycleConsent(private val store: KeyValueStore) {
    fun choice(): ConsentChoice {
        if (!versionOk()) return ConsentChoice.UNSET
        return when (store.getString(KEY_CHOICE)) {
            "granted" -> ConsentChoice.GRANTED
            "declined" -> ConsentChoice.DECLINED
            else -> ConsentChoice.UNSET
        }
    }

    fun noticeSeen(): Boolean = versionOk() && store.getString(KEY_NOTICE) == "1"

    fun markNoticeSeen() { stamp(); store.putString(KEY_NOTICE, "1") }

    /** Allow, or switching the Settings row on. */
    fun grant() { stamp(); store.putString(KEY_CHOICE, "granted") }

    /** "Not now" and switching the Settings row off are the same thing: nothing is sent and nothing is asked again. */
    fun decline() { stamp(); store.putString(KEY_CHOICE, "declined") }

    private fun versionOk() = store.getString(KEY_VERSION)?.toIntOrNull() == VERSION
    private fun stamp() {
        if (!versionOk()) { store.putString(KEY_CHOICE, ""); store.putString(KEY_NOTICE, "") }
        store.putString(KEY_VERSION, VERSION.toString())
    }

    companion object {
        const val VERSION = 1
        private const val KEY_VERSION = "consent_version"
        private const val KEY_CHOICE = "consent_choice"
        private const val KEY_NOTICE = "notice_seen"
    }
}

object ConsentPolicy {
    /**
     * Whether the daily record and the questions may run, given the person's choice. Allow always counts, turning it off always
     * counts. With no choice: outside the restricted countries it counts once the notice was shown; inside them it never does.
     */
    fun effective(choice: ConsentChoice, noticeSeen: Boolean, restricted: Boolean): Boolean = when (choice) {
        ConsentChoice.GRANTED -> true
        ConsentChoice.DECLINED -> false
        ConsentChoice.UNSET -> !restricted && noticeSeen
    }

    /** What the Settings switch shows: on by default outside the restricted countries, off inside them until Allow. */
    fun switchOn(choice: ConsentChoice, restricted: Boolean): Boolean =
        choice == ConsentChoice.GRANTED || (choice == ConsentChoice.UNSET && !restricted)

    /** Nothing at all while the feature is off. Otherwise one notice: info once outside, Allow / Not now until answered inside. */
    fun notice(featureOn: Boolean, choice: ConsentChoice, noticeSeen: Boolean, restricted: Boolean): NoticeKind = when {
        !featureOn || choice != ConsentChoice.UNSET -> NoticeKind.NONE
        restricted -> NoticeKind.ASK
        !noticeSeen -> NoticeKind.INFO
        else -> NoticeKind.NONE
    }
}
