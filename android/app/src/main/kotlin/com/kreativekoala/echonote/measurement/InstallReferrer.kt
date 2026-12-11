package com.kreativekoala.echonote.measurement

import java.net.URLDecoder

/**
 * Reduces the Google Play install referrer to two closed labels. Same label set and rules as RiddleVerse's `InstallReferrerParser`
 * (docs/install-referrer.md there), minus the rules for its own share page; copied by design, not by dependency.
 *
 * The raw referrer string, any click id (`gclid`) and any other value stay on the phone for the length of one call and are never
 * stored or sent: only [sourceOf] and [campaignOf] results leave the parser.
 */
object InstallReferrerParser {
    /** Remote flag (in app-flags.json) that lets the app read the referrer at all. Needs `language_funnel` too, since the labels travel as its events. */
    const val FLAG = "install_referrer_read"

    /** Keep in step with the fixture's `labels` (a test compares). */
    val LABELS = setOf("none", "organic", "invite", "share", "web", "ads", "other")

    /** The campaign names we may put on our own Play links. `none` = no campaign, `other` = someone else's. Keep in step with the fixture's `campaigns`. */
    val OWN_CAMPAIGNS = setOf("exp100_c")
    val CAMPAIGNS = OWN_CAMPAIGNS + setOf("none", "other")

    private const val MAX_CHARS = 1024

    private fun decode(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (_: Throwable) { s }

    /** The decoded key=value pairs (keys and values lower-cased, first duplicate wins), or null for an empty string. Play normally returns the value decoded once; a value without "=" is decoded up to twice. */
    private fun pairs(raw: String?): Map<String, String>? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        var s = text
        repeat(2) { if (!s.contains('=') && s.contains('%')) s = decode(s) }
        val kv = HashMap<String, String>()
        for (part in s.split('&')) {
            val i = part.indexOf('=')
            if (i <= 0) continue
            kv.putIfAbsent(decode(part.substring(0, i)).trim().lowercase(), decode(part.substring(i + 1)).trim().lowercase())
        }
        return kv
    }

    /**
     * One of [LABELS]. Never throws. Rules, first match wins:
     *  1. utm_medium=invite                              -> invite   (reserved; nothing produces it yet)
     *  2. utm_source=share or src=share                  -> share
     *  3. a gclid parameter, or utm_medium=cpc           -> ads
     *  4. utm_source=web                                 -> web
     *  5. utm_source=google-play and utm_medium=organic  -> organic
     *  6. utm_source=(not set) and utm_medium=(not set)  -> none
     *  7. anything else, or more than 1024 characters    -> other
     * A missing or blank string is `none`.
     */
    fun sourceOf(raw: String?): String = try {
        val text = raw?.trim().orEmpty()
        if (text.length > MAX_CHARS) "other" else {
            val kv = pairs(raw)
            if (kv == null) "none" else {
                val medium = kv["utm_medium"]
                val source = kv["utm_source"]
                when {
                    medium == "invite" -> "invite"
                    source == "share" || kv["src"] == "share" -> "share"
                    kv.containsKey("gclid") || medium == "cpc" -> "ads"
                    source == "web" -> "web"
                    source == "google-play" && medium == "organic" -> "organic"
                    source == "(not set)" && medium == "(not set)" -> "none"
                    else -> "other"
                }
            }
        }
    } catch (_: Throwable) { "other" }

    /** One of [CAMPAIGNS]: the `utm_campaign` value when it is on our own list, `none` when there is none, otherwise `other`. Never throws. */
    fun campaignOf(raw: String?): String = try {
        val text = raw?.trim().orEmpty()
        if (text.length > MAX_CHARS) "other" else {
            val value = pairs(raw)?.get("utm_campaign")
            when {
                value.isNullOrEmpty() -> "none"
                value in OWN_CAMPAIGNS -> value
                else -> "other"
            }
        }
    } catch (_: Throwable) { "other" }
}

/** What the Play service answered. [raw] is only meaningful when [ok]. A not-ok answer is retried on the next launch. */
class ReferrerAnswer(val ok: Boolean, val raw: String?)

/** Reads the Play install referrer; the Android implementation is [PlayReferrerSource]. */
fun interface ReferrerSource {
    /** Calls [onAnswer] at most once, on any thread. */
    fun read(onAnswer: (ReferrerAnswer) -> Unit)
}

/**
 * Reads the referrer once per install and hands the two labels on. Does nothing at all (the source is not even created) when
 * the install is older than 7 days or the labels were already recorded. Only the labels are stored (`referrer_src`, `referrer_cmp`).
 */
class ReferrerCollector(
    private val store: KeyValueStore,
    private val source: () -> ReferrerSource,
    private val report: (src: String, cmp: String) -> Unit
) {
    fun run(installTimeMs: Long, nowMs: Long) {
        if (store.getString(K_SRC) != null) return
        if (!InstallAge.eligible(installTimeMs, nowMs)) return
        source().read { answer ->
            if (!answer.ok) return@read
            val src = InstallReferrerParser.sourceOf(answer.raw)
            val cmp = InstallReferrerParser.campaignOf(answer.raw)
            if (store.getString(K_SRC) != null) return@read
            store.putString(K_CMP, cmp)
            store.putString(K_SRC, src)
            report(src, cmp)
        }
    }

    companion object {
        const val K_SRC = "referrer_src"
        const val K_CMP = "referrer_cmp"
    }
}
