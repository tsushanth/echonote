package com.kreativekoala.echonote.lifecycle

import com.kreativekoala.echonote.diagnostics.ReportFlow
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** The only screen and error ids that may leave the phone. Everything else is dropped, so free text can never slip in. */
object LifecycleVocabulary {
    /** Navigation routes of the bottom bar plus the two full-screen overlays. */
    val SCREENS: Set<String> = linkedSetOf("recordings", "folders", "favorites", "settings", "recording", "playback")

    fun screenOf(route: String?): String? = route?.substringBefore('/')?.substringBefore('?')?.takeIf { it in SCREENS }

    /** One short code per failure flow of the app's own failure reporter. Exhaustive, so a new flow cannot be forgotten. */
    fun errorOf(flow: ReportFlow): String = when (flow) {
        ReportFlow.CRASH -> "crash"
        ReportFlow.TRANSCRIPTION_RUN -> "tx_run"
        ReportFlow.TRANSCRIPTION_SPEAKERS -> "tx_speakers"
        ReportFlow.TRANSCRIPTION_UNCERTAIN_WORDS -> "tx_uncertain"
        ReportFlow.TRANSCRIPTION_LIVE -> "tx_live"
        ReportFlow.MODEL_DOWNLOAD -> "model_dl"
        ReportFlow.MODEL_VERIFY -> "model_verify"
        ReportFlow.MODEL_LOAD -> "model_load"
        ReportFlow.RECORDING_START -> "rec_start"
        ReportFlow.RECORDING_WRITE -> "rec_write"
        ReportFlow.RECORDING_PAUSE -> "rec_pause"
        ReportFlow.RECORDING_STOP -> "rec_stop"
        ReportFlow.BILLING_ENTITLEMENT -> "billing"
        ReportFlow.SHARE_IMPORT -> "share_import"
        ReportFlow.SHARE_EXPORT -> "share_export"
        ReportFlow.PLAYBACK_SUMMARY -> "play_summary"
        ReportFlow.PLAYBACK_TRIM -> "play_trim"
        ReportFlow.APP_START -> "app_start"
    }

    /** A recording an earlier process lost track of was put back (not a flow of the failure reporter). */
    const val ERROR_RECOVERED = "rec_recovered"

    val ERRORS: Set<String> = ReportFlow.entries.map { errorOf(it) }.toSet() + ERROR_RECOVERED

    fun errorOrNull(code: String?): String? = code?.takeIf { it in ERRORS }
}

/** How often the person has been asked something. Persisted so the limits survive restarts. */
data class PromptLimits(
    val shownTotal: Int = 0,
    /** UTC epoch day of the last prompt shown, -1 if none. */
    val lastShownDay: Long = -1,
    /** No prompt before this UTC epoch day (set after "Not now" and after an answer), -1 if none. */
    val snoozeUntilDay: Long = -1,
    /** "Do not ask again". Survives until the on-phone record is wiped. */
    val never: Boolean = false,
    val perTrigger: Map<String, Int> = emptyMap(),
)

/**
 * What the phone remembers about this install, for the daily heartbeat and the prompt limits. No personal data: a random id,
 * counters, two short ids from the fixed vocabulary above. Never text the user typed or recorded.
 */
data class LifecycleState(
    val installId: String = "",
    /** UTC epoch day of the first launch seen by this feature. */
    val firstDay: Long = 0,
    val sessions: Int = 0,
    /** UTC epoch day of the previous cold start (before the current one), -1 if none. Drives the "welcome back" question. */
    val previousSessionDay: Long = -1,
    val lastSessionDay: Long = -1,
    val lastScreen: String? = null,
    val lastError: String? = null,
    val lastHeartbeatDay: Long = -1,
    val retryNotBeforeMs: Long = 0,
    val failures: Int = 0,
    val prompts: PromptLimits = PromptLimits(),
) {
    fun toJson(): String {
        val per = JSONObject().also { o -> prompts.perTrigger.forEach { (k, v) -> o.put(k, v) } }
        return JSONObject()
            .put("iid", installId).put("first", firstDay).put("sessions", sessions)
            .put("prev", previousSessionDay).put("last", lastSessionDay)
            .put("screen", lastScreen ?: JSONObject.NULL).put("error", lastError ?: JSONObject.NULL)
            .put("hb", lastHeartbeatDay).put("retry", retryNotBeforeMs).put("fail", failures)
            .put("p_total", prompts.shownTotal).put("p_last", prompts.lastShownDay).put("p_snooze", prompts.snoozeUntilDay)
            .put("p_never", prompts.never).put("p_per", per)
            .toString()
    }

    companion object {
        fun fromJson(s: String): LifecycleState? = try {
            val o = JSONObject(s)
            val per = HashMap<String, Int>()
            o.optJSONObject("p_per")?.let { p -> p.keys().forEach { k -> per[k] = p.optInt(k) } }
            LifecycleState(
                installId = o.optString("iid"), firstDay = o.optLong("first"), sessions = o.optInt("sessions"),
                previousSessionDay = o.optLong("prev", -1), lastSessionDay = o.optLong("last", -1),
                lastScreen = if (o.isNull("screen")) null else LifecycleVocabulary.SCREENS.firstOrNull { it == o.optString("screen") },
                lastError = if (o.isNull("error")) null else LifecycleVocabulary.errorOrNull(o.optString("error")),
                lastHeartbeatDay = o.optLong("hb", -1), retryNotBeforeMs = o.optLong("retry"), failures = o.optInt("fail"),
                prompts = PromptLimits(
                    shownTotal = o.optInt("p_total"), lastShownDay = o.optLong("p_last", -1), snoozeUntilDay = o.optLong("p_snooze", -1),
                    never = o.optBoolean("p_never"), perTrigger = per,
                ),
            )
        } catch (e: Exception) {
            null
        }
    }
}

/** Where the state lives. Production: a file in noBackupFilesDir, so a restore to a new phone makes a NEW install id. */
interface LifecycleStore {
    fun load(): LifecycleState
    fun save(state: LifecycleState)
    fun clear()
}

class InMemoryLifecycleStore(var state: LifecycleState = LifecycleState()) : LifecycleStore {
    override fun load() = state
    override fun save(state: LifecycleState) { this.state = state }
    override fun clear() { state = LifecycleState() }
}

/** One small JSON file, written to a temp file and renamed so a crash cannot leave half a file. Never throws. */
class FileLifecycleStore(private val file: File) : LifecycleStore {
    override fun load(): LifecycleState = try {
        if (file.exists()) LifecycleState.fromJson(file.readText()) ?: LifecycleState() else LifecycleState()
    } catch (e: Exception) {
        LifecycleState()
    }

    override fun save(state: LifecycleState) {
        try {
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(state.toJson())
            if (!tmp.renameTo(file)) { file.writeText(state.toJson()); tmp.delete() }
        } catch (_: Exception) {
        }
    }

    override fun clear() {
        try { file.delete() } catch (_: Exception) {}
    }
}

const val MS_PER_DAY = 86_400_000L
fun epochDay(ms: Long): Long = Math.floorDiv(ms, MS_PER_DAY)

/**
 * The pure logic: counting sessions, remembering the last screen and error, deciding when a heartbeat is due and how to back
 * off. Android-free, so it is unit tested on the JVM with a fake clock.
 */
class LifecycleRecorder(
    private val store: LifecycleStore,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val lock = Any()
    private var state: LifecycleState = store.load()

    fun snapshot(): LifecycleState = synchronized(lock) { state }

    fun installId(): String = synchronized(lock) {
        if (state.installId.isEmpty()) update { it.copy(installId = newId()) }
        state.installId
    }

    /** Once per cold start. Returns the days since the previous cold start (null on the first ever). */
    fun onSessionStart(nowMs: Long): Long? = synchronized(lock) {
        val today = epochDay(nowMs)
        val prev = state.lastSessionDay
        update {
            it.copy(
                installId = it.installId.ifEmpty { newId() },
                firstDay = if (it.firstDay == 0L) today else it.firstDay,
                sessions = it.sessions + 1,
                previousSessionDay = prev,
                lastSessionDay = today,
            )
        }
        if (prev < 0) null else today - prev
    }

    fun onScreen(route: String?): Unit = synchronized(lock) {
        val id = LifecycleVocabulary.screenOf(route) ?: return
        if (id != state.lastScreen) update { it.copy(lastScreen = id) }
    }

    fun onError(code: String?): Unit = synchronized(lock) {
        val id = LifecycleVocabulary.errorOrNull(code) ?: return
        if (id != state.lastError) update { it.copy(lastError = id) }
    }

    /** One heartbeat per UTC day, and not before a back-off from earlier failures has passed. */
    fun heartbeatDue(nowMs: Long): Boolean = synchronized(lock) {
        state.installId.isNotEmpty() && epochDay(nowMs) > state.lastHeartbeatDay && nowMs >= state.retryNotBeforeMs
    }

    fun markHeartbeatSent(nowMs: Long) = synchronized(lock) {
        update { it.copy(lastHeartbeatDay = epochDay(nowMs), failures = 0, retryNotBeforeMs = 0) }
    }

    /** Back-off 6h, 12h, 24h, then 24h: a dead endpoint costs the phone one short request a day at worst. */
    fun markHeartbeatFailed(nowMs: Long) = synchronized(lock) {
        val n = state.failures + 1
        val wait = minOf(6L shl (n - 1).coerceAtMost(2), 24L) * 3_600_000L
        update { it.copy(failures = n, retryNotBeforeMs = nowMs + wait) }
    }

    fun prompts(): PromptLimits = synchronized(lock) { state.prompts }

    fun updatePrompts(f: (PromptLimits) -> PromptLimits) = synchronized(lock) {
        update { it.copy(prompts = f(it.prompts)) }
    }

    /** Declined or withdrawn consent: forget everything on the phone, including the install id and the prompt limits. */
    fun wipe() = synchronized(lock) {
        store.clear()
        state = LifecycleState()
    }

    private inline fun update(f: (LifecycleState) -> LifecycleState) {
        state = f(state)
        store.save(state)
    }
}
