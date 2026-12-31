package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.diagnostics.ReportFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

private val FAILURE_CHIPS = listOf("lost_recording", "too_slow", "language", "other")
private val RETURN_CHIPS = listOf("not_working", "other_app", "not_needed", "other")

/**
 * The moments at which one question may be asked, and nothing else. The ids are the contract with the server (trigger and chip
 * ids are what it stores); [family] must be one of the server's allowed families.
 */
enum class PromptKind(val trigger: String, val family: String, val maxShows: Int, val chips: List<String>) {
    /** Transcription produced no text (flow `transcription.run`). */
    TRANSCRIPTION_FAILED("transcription_failed", "friction", 2, FAILURE_CHIPS),
    /** A language model did not download or failed its check (flows `model.download`, `model.verify`). */
    MODEL_DOWNLOAD_FAILED("model_download_failed", "friction", 2, FAILURE_CHIPS),
    /** The recording could not be finished or written (flows `recording.stop`, `recording.write`). */
    SAVE_FAILED("save_failed", "friction", 2, FAILURE_CHIPS),
    /** A recording an earlier process lost track of was put back (interrupted by a crash, kill or reboot). */
    RECORDING_RECOVERED("recording_recovered", "friction", 2, FAILURE_CHIPS),
    /** First open after [RiskPromptPolicy.RETURN_AFTER_DAYS] or more days away. */
    RETURN_AFTER_ABSENCE("return_after_absence", "return", 1, RETURN_CHIPS);

    val isReturn: Boolean get() = family == "return"

    companion object {
        /** The failure flows that are a real loss for the person. Other flows only set the last error code. */
        fun forFlow(flow: ReportFlow): PromptKind? = when (flow) {
            ReportFlow.TRANSCRIPTION_RUN -> TRANSCRIPTION_FAILED
            ReportFlow.MODEL_DOWNLOAD, ReportFlow.MODEL_VERIFY -> MODEL_DOWNLOAD_FAILED
            ReportFlow.RECORDING_STOP, ReportFlow.RECORDING_WRITE -> SAVE_FAILED
            ReportFlow.CRASH, ReportFlow.TRANSCRIPTION_SPEAKERS, ReportFlow.TRANSCRIPTION_UNCERTAIN_WORDS, ReportFlow.TRANSCRIPTION_LIVE,
            ReportFlow.MODEL_LOAD, ReportFlow.RECORDING_START, ReportFlow.RECORDING_PAUSE, ReportFlow.BILLING_ENTITLEMENT,
            ReportFlow.SHARE_IMPORT, ReportFlow.SHARE_EXPORT, ReportFlow.PLAYBACK_SUMMARY,
            ReportFlow.PLAYBACK_TRIM, ReportFlow.APP_START -> null
        }
    }
}

/**
 * How often anyone can be asked. Deliberately tight: at most one prompt per app session and per 7 days, 4 in a lifetime, each
 * moment at most twice (the welcome-back question once), a month of quiet after "Not now", two months after an answer, never
 * again after "Do not ask again". All in [PromptLimits], persisted on the phone.
 */
object RiskPromptPolicy {
    const val MIN_GAP_DAYS = 7L
    const val AFTER_DISMISS_DAYS = 30L
    const val AFTER_ANSWER_DAYS = 60L
    const val LIFETIME_MAX = 4
    /** Days away before the welcome-back question may appear on the next open. */
    const val RETURN_AFTER_DAYS = 14L
    /** A failure question that has waited longer than this for a screen to show it on is no longer about "just now". */
    const val PENDING_TTL_MS = 30 * 60_000L

    fun allowed(limits: PromptLimits, kind: PromptKind, today: Long): Boolean =
        !limits.never &&
            limits.shownTotal < LIFETIME_MAX &&
            (limits.snoozeUntilDay < 0 || today >= limits.snoozeUntilDay) &&
            (limits.lastShownDay < 0 || today - limits.lastShownDay >= MIN_GAP_DAYS) &&
            (limits.perTrigger[kind.trigger] ?: 0) < kind.maxShows

    fun afterShown(l: PromptLimits, kind: PromptKind, today: Long) = l.copy(
        shownTotal = l.shownTotal + 1, lastShownDay = today,
        perTrigger = l.perTrigger + (kind.trigger to ((l.perTrigger[kind.trigger] ?: 0) + 1)),
    )

    fun afterDismiss(l: PromptLimits, today: Long) = l.copy(snoozeUntilDay = today + AFTER_DISMISS_DAYS)
    fun afterAnswer(l: PromptLimits, today: Long) = l.copy(snoozeUntilDay = today + AFTER_ANSWER_DAYS)
    fun afterNever(l: PromptLimits) = l.copy(never = true)
}

/** One question waiting for a screen to show it on. [screen] and [error] are the fixed-vocabulary context at the time. */
data class PromptRequest(val kind: PromptKind, val createdMs: Long, val screen: String?, val error: String?)

/**
 * The wire bodies for POST {base}/v1/signal, in the shape the server's `app_lifecycle_ingest_signal` accepts:
 * `type` = answer (one chip, optional note, context) or event (an aggregate counter with no id and no text).
 */
object RiskPromptPayload {
    const val MAX_NOTE = 500

    fun answer(
        req: PromptRequest, installId: String, chip: String, note: String?,
        appVersion: String, osSdk: Int, lang: String?,
    ): String? {
        if (chip !in req.kind.chips || installId.isEmpty()) return null
        val o = JSONObject()
            .put("app", HeartbeatPayload.APP).put("type", "answer")
            .put("form", req.kind.family).put("trigger", req.kind.trigger)
            .put("sig_id", installId).put("answer", JSONArray().put(chip))
            .put("app_version", appVersion.take(32)).put("os_sdk", osSdk)
        lang?.takeIf { it.length in 2..3 }?.let { o.put("locale", it.lowercase()) }
        cleanNote(note)?.let { o.put("note", it) }
        val ctx = JSONObject()
        req.screen?.let { ctx.put("screen", it) }
        req.error?.let { ctx.put("error", it) }
        if (ctx.length() > 0) o.put("ctx", ctx)
        return o.toString()
    }

    /** event is one of shown, answered, dismissed (the server also knows ignored, which this app does not send). */
    /**
     * [tagTrigger] marks store robots and non-Play installs (RatingKit RobotDevice: `model_download_failed.robot`), like the other
     * id-free counters, so a Play pre-launch device's dialog is never read as a person's (2026-12-29: the one
     * `model_download_failed` shown on 12-28 was a OnePlus A0001 test robot).
     */
    fun event(kind: PromptKind, event: String, tagTrigger: (String) -> String = { it }): String =
        JSONObject().put("app", HeartbeatPayload.APP).put("type", "event")
            .put("form", kind.family).put("trigger", safeTag(kind.trigger, tagTrigger)).put("event", event).put("n", 1).toString()

    /** The server takes `^[A-Za-z0-9][A-Za-z0-9_.-]{0,47}$`; anything else falls back to the plain trigger. */
    internal fun safeTag(trigger: String, tagTrigger: (String) -> String): String {
        val t = try { tagTrigger(trigger) } catch (_: Throwable) { trigger }
        return if (Regex("^[A-Za-z0-9][A-Za-z0-9_.-]{0,47}$").matches(t)) t else trigger
    }

    fun cleanNote(note: String?): String? = note?.trim()?.take(MAX_NOTE)?.trim()?.takeIf { it.isNotEmpty() }
}

/**
 * Decides whether a question may be asked, holds the one that is waiting, and builds what to send. Knows nothing about the
 * network or the UI: the reporter sends the returned bodies, the dialog host shows [pending].
 */
class RiskPromptController(private val recorder: LifecycleRecorder, private val tagTrigger: (String) -> String = { it }) {
    private val lock = Any()
    private val _pending = MutableStateFlow<PromptRequest?>(null)
    val pending: StateFlow<PromptRequest?> = _pending.asStateFlow()

    /** One prompt per app session (this object lives as long as the process). */
    private var shownThisSession = false

    /** Queues [kind] if every limit allows it. Returns whether it was queued. */
    fun request(kind: PromptKind, nowMs: Long): Boolean = synchronized(lock) {
        val current = _pending.value
        if (current != null && nowMs - current.createdMs <= RiskPromptPolicy.PENDING_TTL_MS) return false
        if (shownThisSession) return false
        if (!RiskPromptPolicy.allowed(recorder.prompts(), kind, epochDay(nowMs))) return false
        val s = recorder.snapshot()
        _pending.value = PromptRequest(kind, nowMs, s.lastScreen, s.lastError)
        true
    }

    /**
     * The dialog is on screen. Counts it against the limits and returns the counter body to send, or null when the request is
     * stale or was already replaced (nothing is shown then either: the host checks [pending] again).
     */
    fun shown(req: PromptRequest, nowMs: Long): String? = synchronized(lock) {
        if (_pending.value !== req) return null
        if (nowMs - req.createdMs > RiskPromptPolicy.PENDING_TTL_MS && !req.kind.isReturn) { _pending.value = null; return null }
        shownThisSession = true
        recorder.updatePrompts { RiskPromptPolicy.afterShown(it, req.kind, epochDay(nowMs)) }
        RiskPromptPayload.event(req.kind, "shown", tagTrigger)
    }

    /** True when the host may still show [req]. */
    fun showable(req: PromptRequest, nowMs: Long): Boolean = synchronized(lock) {
        _pending.value === req && (req.kind.isReturn || nowMs - req.createdMs <= RiskPromptPolicy.PENDING_TTL_MS)
    }

    /** Returns the bodies to send: the answer, then the counter. Empty if the chip is not allowed for this question. */
    fun answer(req: PromptRequest, chip: String, note: String?, nowMs: Long, appVersion: String, osSdk: Int, lang: String?): List<String> = synchronized(lock) {
        val body = RiskPromptPayload.answer(req, recorder.installId(), chip, note, appVersion, osSdk, lang)
        _pending.value = null
        if (body == null) return emptyList()
        recorder.updatePrompts { RiskPromptPolicy.afterAnswer(it, epochDay(nowMs)) }
        listOf(body, RiskPromptPayload.event(req.kind, "answered", tagTrigger))
    }

    /** "Not now" or tapping outside. A month of quiet. */
    fun dismiss(req: PromptRequest, nowMs: Long): String = synchronized(lock) {
        _pending.value = null
        recorder.updatePrompts { RiskPromptPolicy.afterDismiss(it, epochDay(nowMs)) }
        RiskPromptPayload.event(req.kind, "dismissed", tagTrigger)
    }

    /** "Do not ask again". */
    fun never(req: PromptRequest): String = synchronized(lock) {
        _pending.value = null
        recorder.updatePrompts { RiskPromptPolicy.afterNever(it) }
        RiskPromptPayload.event(req.kind, "dismissed", tagTrigger)
    }

    /** Consent withdrawn or feature off: nothing may stay queued. */
    fun clear() = synchronized(lock) { _pending.value = null }
}
