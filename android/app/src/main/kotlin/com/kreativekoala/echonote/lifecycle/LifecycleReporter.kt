package com.kreativekoala.echonote.lifecycle

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.measurement.KeyValueStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Entry point of the optional "anonymous usage information" feature (docs/lifecycle-capture.md): a heartbeat sent at most once
 * per UTC day by WorkManager, and at most one short question after a real problem or a long absence.
 *
 * Why it exists: Android never tells an app it is being removed, so "probably uninstalled" can only be inferred from a heartbeat
 * that stopped, and the person can only be asked while still in the app.
 *
 * Off unless every condition of [LifecycleGate] holds. With the default build (no endpoint, no key) [init] returns at once:
 * no thread, no WorkManager call, no stored value, no request. With an endpoint compiled in but the switch off or the question
 * unanswered, the only things that happen are reading two small preferences files on a short-lived background thread and
 * showing nothing. All work runs on one background thread; the hooks only submit a task, so the UI never waits on this.
 */
object LifecycleReporter {
    private const val TAG = "Lifecycle"
    private const val CONSENT_PREFS = "lifecycle_consent_v1"
    /** AppFlags (the language funnel's shared fetch of app-flags.json) stores its answers here. */
    private const val FLAG_PREFS = "language_funnel_v1"
    private const val WORK_DAILY = "lifecycle_heartbeat"
    private const val WORK_NOW = "lifecycle_heartbeat_now"
    private const val TAG_SIGNAL = "lifecycle_signal"

    /**
     * What the screens need: is the feature switched on, which one-time notice (if any) to show, and whether the Settings switch
     * reads on. [restricted] = EEA, UK, Switzerland or unknown.
     */
    data class UiState(val featureOn: Boolean, val notice: NoticeKind, val switchOn: Boolean, val restricted: Boolean)

    private val _ui = MutableStateFlow(UiState(false, NoticeKind.NONE, false, true))
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val _installId = MutableStateFlow<String?>(null)
    /** The random install id while the record is being kept (so Settings can show it for copying), else null. */
    val installId: StateFlow<String?> = _installId.asStateFlow()

    private val _prompt = MutableStateFlow<PromptRequest?>(null)
    /** The one question waiting for a screen to show it on, or null. */
    val prompt: StateFlow<PromptRequest?> = _prompt.asStateFlow()

    @Volatile private var appCtx: Context? = null
    @Volatile private var exec: ExecutorService? = null
    @Volatile private var on = false
    @Volatile private var declinedState = false
    /** The person tapped Not now or switched the record off. The id-free Enjoy counters (feedback/RatingCounters) respect it too. */
    val declined: Boolean get() = declinedState
    private var recorder: LifecycleRecorder? = null      // exec thread only
    private var controller: RiskPromptController? = null // exec thread only

    /** Call once from Application.onCreate. Does nothing at all without an endpoint and a key in the build. Never throws. */
    fun init(context: Context) {
        try {
            if (LifecycleGate.baseUrl(BuildConfig.LIFECYCLE_BASE_URL) == null || BuildConfig.LIFECYCLE_APP_KEY.isBlank()) return
            if (exec != null) return
            appCtx = context.applicationContext
            exec = ThreadPoolExecutor(0, 1, 20, TimeUnit.SECONDS, LinkedBlockingQueue()) { r ->
                Thread(r, "lifecycle").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
            }
            submit { refreshNow() }
        } catch (t: Throwable) {
            Log.d(TAG, "lifecycle off: ${t.message}")
        }
    }

    /** The shared flag fetch finished (see LanguageFunnel): look at the switch again. */
    fun onFlagsRefreshed() { submit { refreshNow() } }

    // ---- hooks: all are no-ops (a volatile read) when the feature is not initialised -------------------------------------

    /** Once per user-visible app start (MainActivity, not a rotation). */
    fun onSessionStart() = submit { sessionStartNow() }

    fun onScreen(route: String?) = submit { if (on) rec().onScreen(route) }

    /** Every handled failure of the app's failure reporter passes here. Sets the last error code; a real loss may queue the one question. */
    fun onFailure(flow: ReportFlow) = submit {
        if (!on) return@submit
        rec().onError(LifecycleVocabulary.errorOf(flow))
        PromptKind.forFlow(flow)?.let { askNow(it) }
    }

    /** RecordingRecovery put [count] recordings back after an interruption. */
    fun onRecordingsRecovered(count: Int) = submit {
        if (!on || count <= 0) return@submit
        rec().onError(LifecycleVocabulary.ERROR_RECOVERED)
        askNow(PromptKind.RECORDING_RECOVERED)
    }

    // ---- consent (called from the dialogs) ---------------------------------------------------------------------------------

    /** The one-time notice is on screen. Outside the restricted countries this is what starts the daily record. */
    fun noticeShown(kind: NoticeKind) = submit {
        val c = appCtx ?: return@submit
        if (kind != NoticeKind.INFO) return@submit
        LifecycleConsent(kv(c, CONSENT_PREFS)).markNoticeSeen()
        refreshNow()
        if (on) sessionStartNow() // the app is open right now: that is the first session of this record
    }

    /** Allow on the notice, or the Settings switch turned on. */
    fun grantConsent() = submit {
        val c = appCtx ?: return@submit
        LifecycleConsent(kv(c, CONSENT_PREFS)).grant()
        refreshNow()
        if (on) sessionStartNow() // the app is open right now: that is the first session of this record
    }

    /** "Not now" on the notice, or the Settings switch turned off: nothing more is sent, the on-phone record is deleted. */
    fun declineConsent() = submit { declineNow() }

    private fun declineNow() {
        val c = appCtx ?: return
        LifecycleConsent(kv(c, CONSENT_PREFS)).decline()
        wipeLocal(c)
        try { cancelWork(c) } catch (_: Throwable) { }
        refreshNow()
    }

    /**
     * Settings > "Delete my usage data". Runs on the lifecycle thread (never the UI thread) and reports back on it: [onResult] must hop to
     * the UI itself. Asks the server to delete every record for this install id; only when the server confirms does capture switch off
     * (the Settings switch turns off, the local id, counters and queued answers are wiped). A failure changes nothing, so the person can retry.
     */
    fun deleteMyData(onResult: (DeleteOutcome) -> Unit) {
        val e = exec
        if (e == null) { onResult(DeleteOutcome.FAILED); return }
        try {
            e.execute {
                val out = try {
                    val id = if (on) rec().snapshot().installId.takeIf { it.isNotEmpty() } else null
                    val sender = LifecycleSender(BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY)
                    LifecycleDeletion.deleteMyData(on, id, { sender.delete(it) }, ::declineNow)
                } catch (t: Throwable) {
                    Log.d(TAG, "delete failed: ${t.message}")
                    DeleteOutcome.FAILED
                }
                try { onResult(out) } catch (_: Throwable) { }
            }
        } catch (_: Throwable) {
            onResult(DeleteOutcome.FAILED)
        }
    }

    /**
     * One [InstallSteps] row tied to the install id. Only while the usage record is on (consent); otherwise nothing at all.
     * [name] must already be a valid step code ([InstallSteps.name]).
     */
    fun step(name: String) = submit { stepNow(name) }

    private fun stepNow(name: String?) {
        if (!on || name == null) return
        val body = InstallSteps.body(rec().installId(), name, BuildConfig.VERSION_NAME) ?: return
        enqueue(body, SignalWorker.KIND_TASK)
    }

    // ---- the one question -------------------------------------------------------------------------------------------------

    fun promptShown(req: PromptRequest) = submit {
        val body = controller?.shown(req, System.currentTimeMillis()) ?: run { if (_prompt.value === req) _prompt.value = null; return@submit }
        enqueueSignals(listOf(body))
        stepNow(InstallSteps.name("pr_", req.kind.trigger))
    }

    fun promptAnswered(req: PromptRequest, chip: String, note: String?) = submit {
        _prompt.value = null
        val bodies = controller?.answer(req, chip, note, System.currentTimeMillis(), BuildConfig.VERSION_NAME, Build.VERSION.SDK_INT, Locale.getDefault().language).orEmpty()
        if (on) enqueueSignals(bodies)
    }

    fun promptDismissed(req: PromptRequest) = submit {
        _prompt.value = null
        controller?.dismiss(req, System.currentTimeMillis())?.let { if (on) enqueueSignals(listOf(it)) }
    }

    fun promptNever(req: PromptRequest) = submit {
        _prompt.value = null
        controller?.never(req)?.let { if (on) enqueueSignals(listOf(it)) }
    }

    // ---- work (exec thread) -----------------------------------------------------------------------------------------------

    private fun submit(block: () -> Unit) {
        val e = exec ?: return
        try {
            e.execute { try { block() } catch (t: Throwable) { Log.d(TAG, "lifecycle task failed: ${t.message}") } }
        } catch (_: Throwable) {
        }
    }

    private fun refreshNow() {
        val c = appCtx ?: return
        val remote = LifecycleGate.remoteValue(kv(c, FLAG_PREFS).getString(LifecycleGate.FLAG_PREF_KEY))
        val featureOn = LifecycleGate.featureOn(
            BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY, BuildConfig.DEBUG,
            testEnvironment = FailureReporter.isTestEnvironment(c), remote = remote, buildDefault = BuildConfig.LIFECYCLE_DEFAULT,
        )
        val consent = LifecycleConsent(kv(c, CONSENT_PREFS))
        val choice = consent.choice()
        declinedState = choice == ConsentChoice.DECLINED
        val seen = consent.noticeSeen()
        val restricted = RegionGate.restricted(countrySignals(c))
        on = LifecycleGate.active(featureOn, ConsentPolicy.effective(choice, seen, restricted))
        _ui.value = UiState(featureOn, ConsentPolicy.notice(featureOn, choice, seen, restricted), ConsentPolicy.switchOn(choice, restricted), restricted)
        _installId.value = if (on) rec().installId() else null
        try {
            if (on) {
                WorkManager.getInstance(c).enqueueUniquePeriodicWork(
                    WORK_DAILY, ExistingPeriodicWorkPolicy.KEEP,
                    // 24 h period with a 6 h flex window: the phones of one day do not all call in the same minute.
                    PeriodicWorkRequestBuilder<HeartbeatWorker>(24, TimeUnit.HOURS, 6, TimeUnit.HOURS).setConstraints(constraints()).build()
                )
            } else {
                _prompt.value = null
                controller?.clear()
                // Only a phone that was recording can have anything scheduled; WorkManager is not touched on any other phone.
                if (choice == ConsentChoice.GRANTED || seen || recorderFile(c).exists()) cancelWork(c)
            }
        } catch (t: Throwable) {
            Log.d(TAG, "scheduling failed: ${t.message}")
        }
    }

    private fun cancelWork(c: Context) {
        val wm = WorkManager.getInstance(c)
        wm.cancelUniqueWork(WORK_DAILY)
        wm.cancelUniqueWork(WORK_NOW)
        wm.cancelAllWorkByTag(TAG_SIGNAL)
    }

    private fun sessionStartNow() {
        if (!on) return
        val c = appCtx ?: return
        val now = System.currentTimeMillis()
        val r = rec()
        val gap = r.onSessionStart(now)
        if (r.heartbeatDue(now)) {
            // WorkManager's daily slot can be delayed for days by battery buckets, and the first one is 18 to 24 h away.
            WorkManager.getInstance(c).enqueueUniqueWork(
                WORK_NOW, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<HeartbeatWorker>().setConstraints(constraints()).build()
            )
        }
        if (gap != null && gap >= RiskPromptPolicy.RETURN_AFTER_DAYS) askNow(PromptKind.RETURN_AFTER_ABSENCE)
    }

    private fun askNow(kind: PromptKind) {
        val ctl = controller ?: return
        if (ctl.request(kind, System.currentTimeMillis())) _prompt.value = ctl.pending.value
    }

    private fun rec(): LifecycleRecorder {
        recorder?.let { return it }
        val c = appCtx!!
        val r = LifecycleRecorder(FileLifecycleStore(recorderFile(c)))
        recorder = r
        val robot = try { com.kreativekoala.ratingkit.RobotDevice.reason(c) } catch (_: Throwable) { null }
        controller = RiskPromptController(r) { trigger -> com.kreativekoala.ratingkit.RobotDevice.tagTrigger(trigger, robot) }
        return r
    }

    private fun wipeLocal(c: Context) {
        recorder?.wipe() ?: FileLifecycleStore(recorderFile(c)).clear()
        recorder = null
        controller?.clear()
        controller = null
        _prompt.value = null
    }

    /** Called by [HeartbeatWorker] on a WorkManager thread: runs on the lifecycle thread and waits for it. Never throws. */
    internal fun runHeartbeat() {
        val e = exec ?: return
        try { e.submit { heartbeatNow() }.get(60, TimeUnit.SECONDS) } catch (_: Throwable) { }
    }

    private fun heartbeatNow() {
        if (!on) return
        val c = appCtx ?: return
        val r = rec()
        val now = System.currentTimeMillis()
        if (!r.heartbeatDue(now)) return
        val sender = LifecycleSender(BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY)
        if (!sender.configured) return
        LifecycleDeletion.afterHeartbeat(sender.heartbeat(HeartbeatPayload.build(r.snapshot(), facts(c))), r, now, ::declineNow)
    }

    /** Called by [SignalWorker]. The gate is checked again here, so withdrawing consent also stops answers that were queued. */
    internal fun sendSignal(body: String, kind: String = SignalWorker.KIND_SIGNAL): SendOutcome {
        val e = exec ?: return SendOutcome.REJECTED
        return try {
            e.submit<SendOutcome> {
                val sender = LifecycleSender(BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY)
                if (!on) SendOutcome.REJECTED
                else (if (kind == SignalWorker.KIND_TASK) sender.task(body) else sender.signal(body))
                    .also { if (it == SendOutcome.DELETED) declineNow() } // the server holds nothing for this install any more: capture off
            }.get(60, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            SendOutcome.RETRY_LATER
        }
    }

    private fun enqueueSignals(bodies: List<String>) {
        for (b in bodies) enqueue(b, SignalWorker.KIND_SIGNAL)
    }

    private fun enqueue(b: String, kind: String) {
        val c = appCtx ?: return
        if (!on) return
        val wm = WorkManager.getInstance(c)
        run {
            wm.enqueue(
                OneTimeWorkRequestBuilder<SignalWorker>()
                    .setInputData(Data.Builder().putString(SignalWorker.KEY_BODY, b).putString(SignalWorker.KEY_KIND, kind).build())
                    .setConstraints(constraints()).addTag(TAG_SIGNAL)
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES).build()
            )
        }
    }

    /** Phone region setting, SIM country and network country, read on the phone only (no permission needed); none of the SIM or network codes is sent. */
    private fun countrySignals(c: Context): List<String?> {
        val tm = try { c.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager } catch (_: Throwable) { null }
        fun safe(f: () -> String?): String? = try { f() } catch (_: Throwable) { null }
        return listOf(Locale.getDefault().country, safe { tm?.simCountryIso }, safe { tm?.networkCountryIso })
    }

    private fun facts(c: Context): DeviceFacts {
        val info = try { c.packageManager.getPackageInfo(c.packageName, 0) } catch (e: PackageManager.NameNotFoundException) { null }
        val locale = Locale.getDefault()
        return DeviceFacts(
            appVersion = BuildConfig.VERSION_NAME, versionCode = BuildConfig.VERSION_CODE, osSdk = Build.VERSION.SDK_INT,
            model = Build.MODEL ?: "", country = locale.country.takeIf { it.length == 2 }, lang = locale.language.takeIf { it.length in 2..3 },
            installedDay = info?.firstInstallTime?.takeIf { it > 0 }?.let { epochDay(it) },
            tags = try { com.kreativekoala.ratingkit.DeviceTags.fields(c) } catch (_: Throwable) { emptyMap() },
        )
    }

    /** noBackupFilesDir: not part of Auto Backup (the app has allowBackup=true), so a restore onto a new phone starts a new install id. */
    private fun recorderFile(c: Context) = File(c.noBackupFilesDir, "lifecycle_v1.json")
    private fun constraints() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()

    private fun kv(c: Context, name: String): KeyValueStore {
        val p = c.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)
        return object : KeyValueStore {
            override fun getString(key: String) = p.getString(key, null)
            override fun putString(key: String, value: String) { p.edit().putString(key, value).apply() }
        }
    }
}

/** Runs [LifecycleReporter.runHeartbeat]. Always reports success: a failed heartbeat is retried by the recorder's own back-off. */
class HeartbeatWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        try { LifecycleReporter.runHeartbeat() } catch (_: Throwable) {}
        return Result.success()
    }
}

/** Sends one queued question answer or counter. Retries network trouble up to 3 times, then drops it. Never fails loudly. */
class SignalWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val body = inputData.getString(KEY_BODY) ?: return Result.success()
        val kind = inputData.getString(KEY_KIND) ?: KIND_SIGNAL
        return when (try { LifecycleReporter.sendSignal(body, kind) } catch (_: Throwable) { SendOutcome.RETRY_LATER }) {
            SendOutcome.RETRY_LATER -> if (runAttemptCount < 3) Result.retry() else Result.success()
            SendOutcome.SENT, SendOutcome.REJECTED, SendOutcome.DELETED -> Result.success()
        }
    }

    companion object {
        const val KEY_BODY = "body"
        /** Which endpoint: [KIND_SIGNAL] (/v1/signal, the default for work queued by older builds) or [KIND_TASK] (/v1/task). */
        const val KEY_KIND = "kind"
        const val KIND_SIGNAL = "signal"
        const val KIND_TASK = "task"
    }
}
