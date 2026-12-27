package com.kreativekoala.echonote.feedback

import android.content.Context
import android.os.Build
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.usersignal.CounterEvent
import com.kreativekoala.usersignal.FormFamily
import com.kreativekoala.usersignal.LifecycleEvent
import com.kreativekoala.usersignal.Payload
import com.kreativekoala.usersignal.TransportResult
import com.kreativekoala.usersignal.Transports
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Did a feature work or fail? Id-free daily feature counters (owner 2026-12-26, "add the failure counts now").
 *
 * Each step name (see [Steps]) is sent at most once per install per UTC day as the counter `step.<name>`, so a day's count
 * is the number of installs that hit that outcome that day. Same endpoint, key and body as [RatingCounters]
 * (Supabase app_lifecycle.prompt_counters, app "clearvoice", family pulse, event shown) with the WireExtras device facts
 * (prtest, robot keys); robots and non-Play installs are tagged ".robot" on the trigger. No install id, no transcript text,
 * no file names: only the fixed step names below. Debug builds send nothing, and nothing is sent after the person declined
 * the usage record. A send that fails for a network reason is retried later the same day; a past day is dropped.
 */
object FeatureEvents {
    const val PREFIX = "step."
    private const val PREFS = "feature_step_counters"
    private const val PENDING = "pending:"

    /** The fixed step names this app sends. Nothing else is accepted. */
    object Steps {
        const val EDITOR_SAVED = "editor_saved"
        const val EDITOR_SAVE_FAIL_REJECTED = "editor_save_fail_rejected"
        const val EDITOR_SAVE_FAIL_WRITE = "editor_save_fail_write"
        // Activation push 1.15.30 (79): live words while recording and "Pick an audio file" on first run.
        const val LIVE_SHOWN = "live_shown"
        const val LIVE_FAILED = "live_failed"
        const val LIVE_UNAVAILABLE = "live_unavailable"
        const val PICK_FILE_TAPPED = "pick_file_tapped"
        const val PICK_FILE_OK = "pick_file_ok"
        const val PICK_FILE_FAIL = "pick_file_fail"
        val ALL = setOf(
            EDITOR_SAVED, EDITOR_SAVE_FAIL_REJECTED, EDITOR_SAVE_FAIL_WRITE,
            LIVE_SHOWN, LIVE_FAILED, LIVE_UNAVAILABLE, PICK_FILE_TAPPED, PICK_FILE_OK, PICK_FILE_FAIL
        )

        fun editorFail(reason: String) = if (reason == "write") EDITOR_SAVE_FAIL_WRITE else EDITOR_SAVE_FAIL_REJECTED
    }

    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
    }

    /** Pure once-per-day logic (unit tested). [send] returns true when the item is done (sent or refused for good). */
    class Tracker(
        private val store: Store,
        private val allowed: Set<String>,
        private val today: () -> String,
        private val send: (String) -> Boolean,
    ) {
        fun step(name: String) {
            if (name !in allowed) return
            val day = today()
            if (store.get(name) == day) return
            if (send(PREFIX + name)) {
                store.put(name, day)
                store.put(PENDING + name, "")
            } else {
                store.put(PENDING + name, day)
            }
        }

        /** Re-sends today's steps whose send failed; older ones are dropped. */
        fun flush() {
            val day = today()
            for (name in allowed) {
                val p = store.get(PENDING + name)
                if (p.isNullOrEmpty()) continue
                if (p != day) { store.put(PENDING + name, ""); continue }
                step(name)
            }
        }
    }

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "feature-step-counters").apply { isDaemon = true } }
    @Volatile private var tracker: Tracker? = null

    /** Test hook: every step name passed to [step], before the per-day filter. */
    @Volatile var observer: ((String) -> Unit)? = null

    /** Call once from app start. Never throws, never blocks. */
    fun init(context: Context) {
        try {
            if (BuildConfig.DEBUG || Build.VERSION.SDK_INT < 26 || BuildConfig.LIFECYCLE_APP_KEY.isBlank()) return
            val app = context.applicationContext
            val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val store = object : Store {
                override fun get(key: String): String? = prefs.getString(key, null)
                override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
            }
            val robot = com.kreativekoala.ratingkit.RobotDevice.reason(app)
            val t = Tracker(store, Steps.ALL, ::utcDay) { trigger -> deliver(com.kreativekoala.ratingkit.RobotDevice.tagTrigger(trigger, robot)) }
            tracker = t
            io.execute { try { t.flush() } catch (_: Throwable) {} }
        } catch (_: Throwable) {
        }
    }

    /** An outcome happened. Safe from any thread; never throws. */
    fun step(name: String) {
        try { observer?.invoke(name) } catch (_: Throwable) {}
        val t = tracker ?: return
        if (com.kreativekoala.echonote.lifecycle.LifecycleReporter.declined) return
        try { io.execute { try { t.step(name) } catch (_: Throwable) {} } } catch (_: Throwable) {}
    }

    private fun utcDay(): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date())

    private fun deliver(trigger: String): Boolean {
        val payload = Payload.CounterPayload(CounterEvent("clearvoice", utcDay(), FormFamily.PULSE, trigger, LifecycleEvent.SHOWN))
        return when (Transports.create(BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY).send(payload)) {
            is TransportResult.Retry -> false
            else -> true
        }
    }
}
