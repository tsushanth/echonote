package com.kreativekoala.echonote.service

import android.content.Context
import android.os.Bundle
import android.util.Log
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.echonote.measurement.FunnelGate
import com.kreativekoala.echonote.measurement.FunnelLabels
import com.kreativekoala.echonote.measurement.ModelDownloadInfo
import com.kreativekoala.echonote.feedback.ActionTrail
import com.kreativekoala.enjoy.SessionTrail
import java.util.concurrent.CancellationException
import com.google.firebase.analytics.FirebaseAnalytics
import com.google.firebase.analytics.ktx.analytics
import com.google.firebase.ktx.Firebase

/**
 * Privacy-conscious activation funnel. Every event carries only a fixed event name and, at most, a
 * coarse bucket or a fixed error code. Never audio, transcript text, titles, file names, paths or
 * free-text error messages. Documented in docs/metrics.md.
 *
 * The app is completely free (since 1.9.3), so there are no paywall/purchase events: the funnel is
 * open -> first recording -> first finished transcript -> share/export, which is where a future
 * monetisation decision would have to be measured.
 */
interface FunnelSink {
    fun log(name: String, params: Map<String, String> = emptyMap())

    /** A user property (one fixed value per install) so existing events can be segmented. Optional. */
    fun setUserProperty(name: String, value: String) {}
}

/** Remembers which one-time ("first_*") events were already sent, across launches. */
interface OnceStore {
    /** True exactly once per [key]: the first call records it and returns true. */
    fun firstTime(key: String): Boolean

    /** True when [firstTime] was already called for [key]. Does not record anything. */
    fun seen(key: String): Boolean = false
}

class FunnelTracker(
    private val sink: FunnelSink,
    private val once: OnceStore,
    /** Everything the language funnel adds is behind this gate; with [FunnelGate.Off] nothing below differs from before it existed. */
    private val gate: FunnelGate = FunnelGate.Off
) {

    /** The app language and the chosen transcription language as closed labels; empty while the gate is off. */
    private fun languageParams(): Map<String, String> {
        if (!gate.on()) return emptyMap()
        val p = LinkedHashMap<String, String>()
        p["ui_lang"] = gate.uiLanguage()
        gate.transcriptionLanguage()?.let { p["lang"] = it }
        return p
    }

    /** nanoTime of the latest [recordingStarted] (live words start right after it), for the live_words duration; 0 = none. */
    @Volatile private var recordingStartedNs = 0L
    /** The latest recording's live words were shown: its "ok" is recorded once (a later failure is still recorded). */
    @Volatile private var liveWordsCounted = false

    fun recordingStarted() {
        recordingStartedNs = System.nanoTime()
        liveWordsCounted = false
        if (once.firstTime("recording_started")) {
            sink.log("first_recording_started", languageParams())
            // Their own first recording, after they had opened the sample transcript (1.15.29+).
            if (once.seen(SAMPLE_OPENED)) sink.log("first_recording_after_sample")
        }
        sink.log("recording_started")
    }

    fun recordingCompleted(durationMs: Long) {
        val bucket = durationBucket(durationMs)
        if (once.firstTime("recording_completed")) sink.log("first_recording_completed", mapOf("duration" to bucket) + languageParams())
        sink.log("recording_completed", mapOf("duration" to bucket))
    }

    fun transcriptionStarted() = sink.log("transcription_started", languageParams())

    /** [engine] and [recordingMs] describe the run that just finished; they are only sent while the gate is on. */
    fun transcriptionCompleted(engine: AsrEngine? = null, recordingMs: Long = -1) {
        val params = LinkedHashMap<String, String>()
        if (gate.on()) {
            params.putAll(languageParams())
            if (engine != null) params["engine"] = engine.name.lowercase()
            if (recordingMs >= 0) params["duration"] = durationBucket(recordingMs)
        }
        if (once.firstTime("transcription_completed")) sink.log("first_transcription_completed", params)
        sink.log("transcription_completed", params)
    }

    /** [code] is the fixed code the transcription set ([TranscriptionResult.Error.code]); the message is only parsed without it. */
    fun transcriptionFailed(message: String, code: String? = null) =
        sink.log("transcription_failed", mapOf("error_code" to errorCode(message, code)) + languageParams())

    /**
     * The same recording failed twice with one engine: the error card offers the other one ([engine] `fast`/`accurate`,
     * [tapped] when the person took it). [blocked]: both engines had failed twice and the run was not repeated.
     */
    fun transcriptionEngineOffer(engine: String, tapped: Boolean) =
        sink.log("transcription_engine_offer", mapOf("engine" to oneOf(engine, ENGINES), "tapped" to flag(tapped)))

    fun transcriptionRepeatStopped() = sink.log("transcription_repeat_stopped")

    /** A transcription started on its own right after a recording was saved (before its transcription_started). */
    fun transcriptionAutoStarted() = sink.log("transcription_auto_started")

    /** At launch: the previous process was killed while a transcription ran (it ended with no completed/failed event). */
    fun transcriptionInterrupted() = sink.log("transcription_interrupted")

    /** That interrupted transcription was started again (at most once per recording). */
    fun transcriptionResumed() = sink.log("transcription_resumed")

    // Notifications (owner 2026-12-25): fixed names and closed labels only, never titles or transcript text.
    fun notifShown(kind: String) = sink.log("notif_shown", mapOf("kind" to oneOf(kind, NOTIF_KINDS)))
    fun notifOpened(kind: String) = sink.log("notif_opened", mapOf("kind" to oneOf(kind, NOTIF_KINDS)))
    fun notifPermission(granted: Boolean, source: String) =
        sink.log("notif_permission", mapOf("result" to if (granted) "granted" else "denied", "source" to oneOf(source, NOTIF_SOURCES)))
    // --- First run (1.15.29): big Record button on the empty list, mic asked on tap, sample transcript. ---

    /** A Record button was tapped. [source]: `first_run` (big empty-list button), `list` (round button), `recorder`, `sample`. */
    fun recordTapped(source: String) = sink.log("record_tapped", mapOf("source" to oneOf(source, RECORD_SOURCES)))

    /** The answer to the microphone question, asked when Record is tapped (no longer at launch). */
    fun micPermission(granted: Boolean) {
        val result = if (granted) "granted" else "denied"
        if (once.firstTime("mic_permission")) sink.log("first_mic_permission", mapOf("result" to result))
        sink.log("mic_permission", mapOf("result" to result))
    }

    /** "Open Settings" in the microphone dialog: the way back after a denial. */
    fun micSettingsOpened() = sink.log("mic_settings_opened")

    /** The bundled sample transcript was opened (it is not a recording and never counts as one). */
    fun sampleOpened() {
        if (once.firstTime(SAMPLE_OPENED)) sink.log("first_sample_opened")
        sink.log("sample_opened")
    }

    // --- Activation push 1.15.30 (79): live words while recording, "Pick an audio file" on first run. Closed labels only. ---

    /**
     * A live-words outcome in [SessionTrail] (feedback/ActionTrail.kt), timed from the start of the recording ([recordingStarted]),
     * i.e. how long the person waited for words (or for the failure). Memory only. "ok" once per recording.
     */
    private fun liveTrail(outcome: String, code: String?) {
        if (outcome == SessionTrail.OK) {
            if (liveWordsCounted) return
            liveWordsCounted = true
        }
        val started = recordingStartedNs
        val ms = if (started == 0L) 0L else (System.nanoTime() - started) / 1_000_000L
        SessionTrail.record(ActionTrail.LIVE_WORDS, outcome, ms, code)
    }

    /** A live-words session is running. [engine]: `vosk` (Fast model) or `ondevice` (the phone's on-device recognizer). */
    fun liveStarted(engine: String) = sink.log("live_started", mapOf("engine" to oneOf(engine, LIVE_ENGINES)))

    /** The first words appeared on screen during this recording (success). Also `first_live_words_shown` once per install. */
    fun liveWordsShown(engine: String) {
        val e = oneOf(engine, LIVE_ENGINES)
        if (once.firstTime("live_words_shown")) sink.log("first_live_words_shown", mapOf("engine" to e))
        sink.log("live_words_shown", mapOf("engine" to e))
        liveTrail(SessionTrail.OK, null)
    }

    /** Live words stopped during a recording (the recording carries on). */
    fun liveFailed(engine: String, reason: String) {
        val r = oneOf(reason, LIVE_REASONS)
        sink.log("live_failed", mapOf("engine" to oneOf(engine, LIVE_ENGINES), "reason" to r))
        liveTrail(SessionTrail.FAILED, r)
    }

    /** Live words are on but nothing on this phone can give them for this recording. */
    fun liveUnavailable(reason: String) {
        val r = oneOf(reason, LIVE_REASONS)
        sink.log("live_unavailable", mapOf("reason" to r))
        SessionTrail.record(ActionTrail.LIVE_WORDS, ActionTrail.NOT_AVAILABLE, 0L, r) // decided before any session runs
    }

    /** "Pick an audio file" tapped on the first-run screen. */
    fun pickFileTapped(source: String) = sink.log("pick_file_tapped", mapOf("source" to oneOf(source, PICK_SOURCES)))

    /** Outcome of a picked file: `ok` (in the list, opened), `cancel` (picker closed), `fail` (could not be read). */
    fun pickFileResult(source: String, result: String) =
        sink.log("pick_file_result", mapOf("source" to oneOf(source, PICK_SOURCES), "result" to oneOf(result, PICK_RESULTS)))

    fun notifSetting(enabled: Boolean) = sink.log("notif_setting", mapOf("kind" to "transcript_ready", "enabled" to flag(enabled)))

    /**
     * Runs [block] (a model download) and reports start, success or failure with closed labels. Always rethrows.
     * Since 1.15.25 the download events are sent whatever the language-funnel flag says (they never reached Analytics:
     * the flag was off and release builds have no flag address). Only `engine`, `size`, `free` and `reason` go always;
     * the language labels `lang` and `ui_lang` are still added only while the gate is on.
     */
    fun <T> trackModelDownload(info: () -> ModelDownloadInfo, block: () -> T): T {
        val i = try { info() } catch (_: Throwable) { return block() }
        val base = linkedMapOf("engine" to i.engine, "size" to i.size, "free" to i.free)
        if (gate.on()) {
            base["lang"] = i.language
            base["ui_lang"] = gate.uiLanguage()
        }
        sink.log("model_download_started", base)
        // Also ends "model_download" in SessionTrail (feedback/ActionTrail.kt) with the same fixed reason code; memory only.
        val trail = SessionTrail.start(ActionTrail.MODEL_DOWNLOAD)
        try {
            return block().also { sink.log("model_download_completed", base); trail.ok() }
        } catch (e: CancellationException) {
            trail.cancelled()
            throw e // a cancelled download is not a failure; the partial file is kept
        } catch (e: Throwable) {
            val reason = FunnelLabels.downloadFailure(e)
            sink.log("model_download_failed", base + ("reason" to reason))
            trail.failed(reason)
            throw e
        }
    }

    // --- Language funnel (flag `language_funnel`, default off). Nothing below sends anything while the gate is off. ---

    /** Once per install: the first run of a build with the flag on. */
    fun firstLaunch() {
        if (!gate.on()) return
        if (once.firstTime("lf_first_launch")) sink.log("first_launch", mapOf("ui_lang" to gate.uiLanguage()))
    }

    /** Once per install; [src] and [cmp] come from the closed sets in InstallReferrerParser. Also set as user properties so every later event can be sliced by them. */
    fun installReferrer(src: String, cmp: String) {
        if (!gate.on()) return
        if (!once.firstTime("lf_install_referrer")) return
        sink.log("install_referrer", mapOf("src" to src, "cmp" to cmp, "ui_lang" to gate.uiLanguage()))
        sink.setUserProperty("install_src", src)
        sink.setUserProperty("install_cmp", cmp)
    }

    /** Sets the user properties that let GA4 slice every event (also the existing ones) by language. */
    fun languageProperties() {
        if (!gate.on()) return
        sink.setUserProperty("ui_lang", gate.uiLanguage())
        gate.transcriptionLanguage()?.let { sink.setUserProperty("tr_lang", it) }
    }

    /** [what] is one of "recording", "transcript". */
    fun shared(what: String) {
        if (once.firstTime("shared")) sink.log("first_share", mapOf("what" to what))
        sink.log("share", mapOf("what" to what))
    }

    /** Play review ask (RatingKit.setEventListener): fixed names, reasons, counters and timings; no user data. */
    fun rating(name: String, params: Map<String, String>) = sink.log(name, params)

    // --- Listen / Find / Ask. Params are whitelisted below, so text can never reach analytics. ---

    /** [source] is one of "summary", "segment", "transcript", "passage". */
    fun listenStarted(source: String) = sink.log("listen_started", mapOf("source" to oneOf(source, LISTEN_SOURCES)))

    fun listenCompleted(source: String) = sink.log("listen_completed", mapOf("source" to oneOf(source, LISTEN_SOURCES)))

    /** [input] is "typed" or "voice"; [resultCount] becomes a bucket. The query text is never sent. */
    fun findQuery(input: String, resultCount: Int) =
        sink.log("find_query", mapOf("input" to oneOf(input, INPUTS), "results" to countBucket(resultCount)))

    /** [scope] is "all" or "recording". */
    fun findResultOpened(scope: String) = sink.log("find_result_opened", mapOf("scope" to oneOf(scope, SCOPES)))

    fun askQuery(input: String, resultCount: Int) =
        sink.log("ask_query", mapOf("input" to oneOf(input, INPUTS), "results" to countBucket(resultCount)))

    fun askResultOpened(scope: String) = sink.log("ask_result_opened", mapOf("scope" to oneOf(scope, SCOPES)))

    // --- Share target (audio shared into ClearVoice, mostly WhatsApp voice notes). Params are fixed codes only. ---

    /** The normal launcher opened the app. Anyone who has done this is no longer a "came in through a share" first session. */
    fun mainOpened() { once.firstTime(MAIN_OPENED) }

    /**
     * Someone chose ClearVoice in the share sheet. [source] is a [com.kreativekoala.echonote.share.ShareSource] code,
     * [fileCount] becomes a bucket. The first share before the app was ever opened from the launcher marks the install as
     * "via share" for good (user property `via_share`), so every later event can be split by it.
     */
    fun shareTargetOpened(source: String, fileCount: Int) {
        val firstSession = !once.seen(MAIN_OPENED) && !once.seen(SHARE_OPENED)
        once.firstTime(SHARE_OPENED)
        if (firstSession && once.firstTime(VIA_SHARE)) sink.setUserProperty("via_share", "1")
        sink.log(
            "share_target_opened",
            mapOf("source" to oneOf(source, SHARE_SOURCES), "files" to countBucket(fileCount), "first_session" to flag(firstSession))
        )
    }

    /**
     * One file was copied and decoded ([ok]) or could not be ([reason] is a fixed code). [container] and [codec] are closed
     * labels from [com.kreativekoala.echonote.service.audio.AudioSniff] (what the file is), [decoder] which decoder worked
     * (`platform`, `platform_alt`, `wav`, `ogg_opus`, `amr`) and [stage] where a failure happened. No names or paths.
     */
    fun shareDecode(ok: Boolean, reason: String?, container: String? = null, codec: String? = null, decoder: String? = null, stage: String? = null) {
        val params = LinkedHashMap<String, String>()
        if (container != null) params["container"] = oneOf(container, com.kreativekoala.echonote.service.audio.AudioSniff.CONTAINERS)
        if (codec != null) params["codec"] = oneOf(codec, com.kreativekoala.echonote.service.audio.AudioSniff.CODECS)
        if (ok) {
            if (decoder != null) params["decoder"] = oneOf(decoder, DECODERS)
            sink.log("share_decode_ok", params)
        } else {
            params["reason"] = oneOf(reason.orEmpty(), SHARE_REASONS)
            if (stage != null) params["stage"] = oneOf(stage, DECODE_STAGES)
            sink.log("share_decode_fail", params)
        }
    }

    /** The shared audio is in the list and the person landed on it (or on the list for several files). */
    fun shareCompleted(importedCount: Int, failedCount: Int, retried: Boolean) =
        sink.log(
            "share_completed",
            mapOf("files" to countBucket(importedCount), "failed" to countBucket(failedCount), "retried" to flag(retried), "first_session" to flag(once.seen(VIA_SHARE)))
        )

    /** The person tapped Try again after a failure. */
    fun shareRetried() = sink.log("share_retry")

    /** Transcription of shared-in audio finished. [first_session] is true for installs that arrived through a share. */
    fun shareTranscribed() = sink.log("share_transcript_completed", mapOf("first_session" to flag(once.seen(VIA_SHARE))))

    fun shareTranscriptionFailed(message: String, code: String? = null) =
        sink.log("share_transcript_failed", mapOf("error_code" to errorCode(message, code), "first_session" to flag(once.seen(VIA_SHARE))))

    fun premiumRowViewed() = sink.log("premium_row_viewed")

    fun premiumSheetOpened() = sink.log("premium_sheet_opened")

    // --- Organisation and editing (feature events 2026-12-26). Fixed names and closed labels only: never folder names,
    // titles or transcript text. ---

    /** A folder was created. [folderCount] is the number of folders before this one, as a bucket. */
    fun folderCreated(folderCount: Int) = sink.log("folder_created", mapOf("folders" to countBucket(folderCount)))

    /** A recording's star was flipped. [on] is the new state; [source] is where: `list`, `folder`, `favorites`. */
    fun favoriteToggled(on: Boolean, source: String) =
        sink.log("favorite_toggled", mapOf("on" to flag(on), "source" to oneOf(source, FAVORITE_SOURCES)))

    /** The transcript editor opened. [kind]: `paragraph` (timed words) or `plain` (older recording without timings). */
    fun editorOpened(kind: String) = sink.log("editor_opened", mapOf("kind" to oneOf(kind, EDITOR_KINDS)))

    /** A recording was taken back out of the recycle bin. */
    fun recycleRestore() = sink.log("recycle_restore")

    /** A transcript edit was written. [kind]: `paragraph` or `plain`. The text is never sent. */
    fun editorSaved(kind: String) {
        sink.log("editor_saved", mapOf("kind" to oneOf(kind, EDITOR_KINDS)))
        SessionTrail.record(ActionTrail.TRANSCRIPT_EDIT, SessionTrail.OK, 0L) // a save is instant; memory only
    }

    /** A transcript edit could not be written. [reason]: `rejected` (blank, stale range, transcribing) or `write` (database). */
    fun editorSaveFailed(kind: String, reason: String) {
        val r = oneOf(reason, EDITOR_FAIL_REASONS)
        sink.log("editor_save_fail", mapOf("kind" to oneOf(kind, EDITOR_KINDS), "reason" to r))
        SessionTrail.record(ActionTrail.TRANSCRIPT_EDIT, SessionTrail.FAILED, 0L, r)
    }

    companion object {
        val FAVORITE_SOURCES = setOf("list", "folder", "favorites")
        val EDITOR_KINDS = setOf("paragraph", "plain")
        val EDITOR_FAIL_REASONS = setOf("rejected", "write")
        private val LISTEN_SOURCES = setOf("summary", "segment", "transcript", "passage")
        private val INPUTS = setOf("typed", "voice")
        private val SCOPES = setOf("all", "recording")
        private val SHARE_SOURCES = setOf("whatsapp", "whatsapp_business", "telegram", "other", "unknown")
        private val SHARE_REASONS = setOf("copy_failed", "no_space", "too_long", "no_audio", "unreadable")
        val DECODERS = setOf("platform", "platform_alt", "wav", "ogg_opus", "amr", "none")
        val DECODE_STAGES = setOf("extractor", "no_track", "no_decoder", "configure", "decode", "no_output", "fallback_header", "limit")
        private val ENGINES = setOf("fast", "accurate")
        /** Fixed codes a transcription failure can carry ([TranscriptionResult.Error.code]). */
        val ERROR_CODES = setOf(
            "file_missing", "no_speech", "no_audio", "quiet", "low_memory", "model_download", "model_load",
            "engine_unavailable", "needs_bigger_phone", "exception"
        )
        private const val MAIN_OPENED = "main_opened"
        private const val SAMPLE_OPENED = "sample_opened"
        val RECORD_SOURCES = setOf("first_run", "list", "recorder", "sample")
        val LIVE_ENGINES = setOf("vosk", "ondevice")
        val LIVE_REASONS = setOf(
            "old_android", "no_model_below_13", "no_model_no_recognizer", "no_recognizer", "language_not_installed",
            "no_support_answer", "support_language", "support_client", "support_other", "support_server", "support_create",
            "recorder_silenced", "pipe", "ended", "audio", "client", "permission", "network", "busy", "server", "language",
            "too_many", "start", "load", "session", "other",
            // 2026-12-29: first recordings wait for the Fast model; an engine that hears speech but gives no words.
            "no_words", "model_not_ready", "model_download_failed"
        )
        val PICK_SOURCES = setOf("first_run")
        val PICK_RESULTS = setOf("ok", "cancel", "fail")
        private const val SHARE_OPENED = "share_opened"
        private const val VIA_SHARE = "via_share_first_session"

        private fun flag(b: Boolean) = if (b) "1" else "0"
        val NOTIF_KINDS = setOf("transcript_ready", "transcribing")
        val NOTIF_SOURCES = setOf("first_recording_stop")

        private fun oneOf(value: String, allowed: Set<String>) = if (value in allowed) value else "other"

        fun countBucket(n: Int): String = when {
            n <= 0 -> "0"
            n == 1 -> "1"
            n <= 5 -> "2_5"
            n <= 20 -> "6_20"
            else -> "gt_20"
        }

        fun durationBucket(ms: Long): String = when {
            ms < 10_000 -> "lt_10s"
            ms < 60_000 -> "10s_1m"
            ms < 300_000 -> "1_5m"
            ms < 1_800_000 -> "5_30m"
            else -> "gt_30m"
        }

        /** Maps a user-facing error message to a fixed code; the message itself is never sent. */
        fun errorCode(message: String, code: String? = null): String {
            if (code != null) return if (code in ERROR_CODES) code else "other"
            val m = message.lowercase()
            return when {
                "not found" in m -> "file_missing"
                "no speech" in m -> "no_speech"
                "no audio" in m -> "no_audio"
                "not enough memory" in m -> "low_memory"
                "download" in m -> "model_download"
                "fast engine" in m -> "engine_unavailable"
                else -> "other"
            }
        }
    }
}

private class FirebaseSink : FunnelSink {
    private val analytics: FirebaseAnalytics? = try { Firebase.analytics } catch (_: Exception) { null }
    override fun log(name: String, params: Map<String, String>) {
        if (BuildConfig.DEBUG) Log.d("Funnel", "$name $params")
        try {
            val bundle = if (params.isEmpty()) null else Bundle().apply { params.forEach { (k, v) -> putString(k, v) } }
            analytics?.logEvent(name, bundle)
        } catch (_: Exception) { /* analytics must never break the app */ }
    }

    override fun setUserProperty(name: String, value: String) {
        if (BuildConfig.DEBUG) Log.d("Funnel", "user_property $name=$value")
        try { analytics?.setUserProperty(name, value) } catch (_: Exception) { /* analytics must never break the app */ }
    }
}

private class PrefsOnceStore(context: Context) : OnceStore {
    private val prefs = context.getSharedPreferences("funnel_once", Context.MODE_PRIVATE)
    @Synchronized
    override fun firstTime(key: String): Boolean {
        if (prefs.getBoolean(key, false)) return false
        prefs.edit().putBoolean(key, true).apply()
        return true
    }
    override fun seen(key: String): Boolean = prefs.getBoolean(key, false)
}

/** Process-wide tracker; a no-op until [init] runs so tests and previews never touch Firebase. */
object Funnel {
    @Volatile private var tracker: FunnelTracker? = null

    /** [gate] is the language funnel's switch; the default keeps everything as it was. */
    fun init(context: Context, gate: FunnelGate = FunnelGate.Off) {
        tracker = FunnelTracker(FirebaseSink(), PrefsOnceStore(context.applicationContext), gate)
    }

    fun recordingStarted() { tracker?.recordingStarted() }
    fun recordingCompleted(durationMs: Long) { tracker?.recordingCompleted(durationMs) }
    fun transcriptionStarted() { tracker?.transcriptionStarted() }
    fun transcriptionCompleted(engine: AsrEngine? = null, recordingMs: Long = -1) { tracker?.transcriptionCompleted(engine, recordingMs) }
    fun transcriptionFailed(message: String, code: String? = null) { tracker?.transcriptionFailed(message, code) }
    fun transcriptionEngineOffer(engine: String, tapped: Boolean) { tracker?.transcriptionEngineOffer(engine, tapped) }
    fun transcriptionRepeatStopped() { tracker?.transcriptionRepeatStopped() }
    fun transcriptionAutoStarted() { tracker?.transcriptionAutoStarted() }
    fun transcriptionInterrupted() { tracker?.transcriptionInterrupted() }
    fun transcriptionResumed() { tracker?.transcriptionResumed() }
    fun notifShown(kind: String) { tracker?.notifShown(kind) }
    fun notifOpened(kind: String) { tracker?.notifOpened(kind) }
    fun notifPermission(granted: Boolean, source: String) { tracker?.notifPermission(granted, source) }
    fun notifSetting(enabled: Boolean) { tracker?.notifSetting(enabled) }
    fun recordTapped(source: String) { tracker?.recordTapped(source) }
    fun micPermission(granted: Boolean) { tracker?.micPermission(granted) }
    fun micSettingsOpened() { tracker?.micSettingsOpened() }
    fun sampleOpened() { tracker?.sampleOpened() }
    fun liveStarted(engine: String) { tracker?.liveStarted(engine); com.kreativekoala.echonote.lifecycle.InstallSteps.liveStarted(engine) }
    fun liveWordsShown(engine: String) {
        tracker?.liveWordsShown(engine)
        com.kreativekoala.echonote.lifecycle.InstallSteps.liveShown(engine)
        com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.LIVE_SHOWN)
    }
    fun liveFailed(engine: String, reason: String) {
        tracker?.liveFailed(engine, reason)
        com.kreativekoala.echonote.lifecycle.InstallSteps.liveFailed(reason)
        com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.LIVE_FAILED)
    }
    fun liveUnavailable(reason: String) {
        tracker?.liveUnavailable(reason)
        com.kreativekoala.echonote.lifecycle.InstallSteps.liveUnavailable(reason)
        com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.LIVE_UNAVAILABLE)
    }
    fun pickFileTapped(source: String) {
        tracker?.pickFileTapped(source)
        com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.PICK_FILE_TAPPED)
    }
    fun pickFileResult(source: String, result: String) {
        tracker?.pickFileResult(source, result)
        when (result) {
            "ok" -> com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.PICK_FILE_OK)
            "fail" -> com.kreativekoala.echonote.feedback.FeatureEvents.step(com.kreativekoala.echonote.feedback.FeatureEvents.Steps.PICK_FILE_FAIL)
        }
    }
    fun shared(what: String) { tracker?.shared(what) }
    fun listenStarted(source: String) { tracker?.listenStarted(source) }
    fun listenCompleted(source: String) { tracker?.listenCompleted(source) }
    fun findQuery(input: String, resultCount: Int) { tracker?.findQuery(input, resultCount) }
    fun findResultOpened(scope: String) { tracker?.findResultOpened(scope) }
    fun askQuery(input: String, resultCount: Int) { tracker?.askQuery(input, resultCount) }
    fun askResultOpened(scope: String) { tracker?.askResultOpened(scope) }
    fun mainOpened() { tracker?.mainOpened() }
    fun shareTargetOpened(source: String, fileCount: Int) { tracker?.shareTargetOpened(source, fileCount) }
    fun shareDecode(ok: Boolean, reason: String?, container: String? = null, codec: String? = null, decoder: String? = null, stage: String? = null) {
        tracker?.shareDecode(ok, reason, container, codec, decoder, stage)
    }
    fun shareCompleted(importedCount: Int, failedCount: Int, retried: Boolean) { tracker?.shareCompleted(importedCount, failedCount, retried) }
    fun shareRetried() { tracker?.shareRetried() }
    fun shareTranscribed() { tracker?.shareTranscribed() }
    fun shareTranscriptionFailed(message: String, code: String? = null) { tracker?.shareTranscriptionFailed(message, code) }
    fun premiumRowViewed() { tracker?.premiumRowViewed() }
    fun premiumSheetOpened() { tracker?.premiumSheetOpened() }
    fun folderCreated(folderCount: Int) { tracker?.folderCreated(folderCount) }
    fun favoriteToggled(on: Boolean, source: String) { tracker?.favoriteToggled(on, source) }
    fun editorOpened(kind: String) { tracker?.editorOpened(kind) }
    fun recycleRestore() { tracker?.recycleRestore() }
    fun editorSaved(kind: String) { tracker?.editorSaved(kind) }
    fun editorSaveFailed(kind: String, reason: String) { tracker?.editorSaveFailed(kind, reason) }

    /** Also one install-id step per start / finish / failure ([com.kreativekoala.echonote.lifecycle.InstallSteps]; consent only). */
    fun <T> trackModelDownload(info: () -> ModelDownloadInfo, block: () -> T): T {
        val engine = try { info().engine } catch (_: Throwable) { "unknown" }
        com.kreativekoala.echonote.lifecycle.InstallSteps.modelDownloadStarted(engine)
        try {
            val t = tracker
            return (if (t != null) t.trackModelDownload(info, block) else block()).also { com.kreativekoala.echonote.lifecycle.InstallSteps.modelDownloadDone(engine) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            com.kreativekoala.echonote.lifecycle.InstallSteps.modelDownloadFailed(FunnelLabels.downloadFailure(e))
            throw e
        }
    }
    fun firstLaunch() { tracker?.firstLaunch() }
    fun installReferrer(src: String, cmp: String) { tracker?.installReferrer(src, cmp) }
    fun languageProperties() { tracker?.languageProperties() }
    fun rating(name: String, params: Map<String, String>) { tracker?.rating(name, params) }
}
