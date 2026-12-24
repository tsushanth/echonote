package com.kreativekoala.echonote.feedback

import android.content.Context
import android.os.Build
import com.kreativekoala.echonote.BuildConfig
import com.kreativekoala.usersignal.AndroidSignalStores
import com.kreativekoala.usersignal.DeviceInfo
import com.kreativekoala.usersignal.FieldMode
import com.kreativekoala.usersignal.FormConfig
import com.kreativekoala.usersignal.FormFamily
import com.kreativekoala.usersignal.HostState
import com.kreativekoala.usersignal.Localized
import com.kreativekoala.usersignal.Option
import com.kreativekoala.usersignal.Origin
import com.kreativekoala.usersignal.PromptContext
import com.kreativekoala.usersignal.PromptHandle
import com.kreativekoala.usersignal.PromptResult
import com.kreativekoala.usersignal.Question
import com.kreativekoala.usersignal.QuestionType
import com.kreativekoala.usersignal.SignalConfig
import com.kreativekoala.usersignal.SignalEngine
import com.kreativekoala.usersignal.SignalStores
import com.kreativekoala.usersignal.Signals
import com.kreativekoala.usersignal.Transport
import com.kreativekoala.usersignal.Transports
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * "What is not working for you?" behind the Settings "Send feedback" row (UserSignalKit, same pattern as CalcMaster / MeetingMind).
 *
 * User-requested only: the kit always opens it (no session, busy or "Don't ask again" limits for Origin.USER_REQUESTED), and the
 * row falls back to email when it cannot open. "Email us" stays its own Settings row. There is no automatic question here: the
 * welcome-back question is the app's own (lifecycle/RiskPrompts RETURN_AFTER_ABSENCE), so no second return form is added. There is
 * no account and no link to Play's subscription page, so no delete_account / cancel_subscription trigger.
 *
 * The question, answers and buttons are drawn from string resources in [ExitFeedbackHost] (every values-* locale); the English
 * labels below are only the config's wire contract (option ids are what the server stores).
 *
 * Answers go to Supabase (project ScribeAI, app_lifecycle.feedback, app id "clearvoice") with the lifecycle key already compiled
 * in (BuildConfig.LIFECYCLE_APP_KEY, Keychain LIFECYCLE_KEY_CLEARVOICE; a blank key sends nothing). Nothing identifies the person:
 * no install id (sendSigId = false), no context keys, no recordings or transcripts. Only the trigger, the chosen option id, the
 * optional note the person types, app version (+debug for debug builds), Android SDK, language and a coarse days-since-install bucket.
 */
object ExitFeedback {
    const val APP_ID = "clearvoice" // i18n-ok: server app id
    const val TRIGGER_SETTINGS = "settings_feedback" // i18n-ok: trigger id
    const val FORM_SETTINGS = "exit_settings" // i18n-ok: form id
    const val QUESTION_ID = "not_working" // i18n-ok: question id

    /** Option ids (wire values) with the English label; the app shows the string resources from [ExitFeedbackHost]. */
    val NOT_WORKING_REASONS: List<Pair<String, String>> = listOf(
        "transcription" to "Transcripts are not accurate", // i18n-ok: English wire label, UI uses R.string.exit_chip_transcription
        "lost_recording" to "I lost a recording or transcript", // i18n-ok
        "too_slow" to "It is too slow", // i18n-ok
        "language" to "My language does not work well", // i18n-ok
        "missing_feature" to "Something is missing", // i18n-ok
        "other" to "Something else", // i18n-ok
    )

    fun config(): SignalConfig = SignalConfig(
        app = APP_ID,
        forms = listOf(
            FormConfig(
                id = FORM_SETTINGS, family = FormFamily.EXIT, triggers = setOf(TRIGGER_SETTINGS),
                questions = listOf(
                    Question(
                        id = QUESTION_ID, type = QuestionType.CHIPS,
                        prompt = Localized.of("en" to "What is not working for you?"), // i18n-ok: UI uses R.string.exit_feedback_question
                        options = NOT_WORKING_REASONS.map { (id, label) -> Option(id, Localized.of("en" to label)) },
                    ),
                ),
                maxShows = 3, note = FieldMode.OPTIONAL,
            ),
        ),
        ctxKeys = emptyList(),
        sendSigId = false,
    )

    private val _pending = MutableStateFlow<PromptHandle?>(null)
    val pending: StateFlow<PromptHandle?> = _pending.asStateFlow()

    @Volatile private var signals: Signals? = null

    /** For tests: build the engine over any stores and transport. Never held back: the only form is user-requested. */
    fun create(stores: SignalStores, transport: Transport, device: DeviceInfo = DeviceInfo()): Signals =
        SignalEngine(config = config(), stores = stores, transport = transport, device = device, host = HostState { emptySet() })

    /** "1.2.3" in release, "1.2.3+debug" in debug builds, so test answers are easy to tell apart (and delete). */
    fun versionLabel(versionName: String, debug: Boolean): String = if (debug) "$versionName+debug" else versionName

    private fun engine(context: Context): Signals? {
        signals?.let { return it }
        if (Build.VERSION.SDK_INT < 26) return null
        return synchronized(this) {
            signals ?: try {
                create(
                    stores = AndroidSignalStores.create(context.applicationContext, "exit_feedback_signals"),
                    transport = Transports.create(BuildConfig.LIFECYCLE_BASE_URL, BuildConfig.LIFECYCLE_APP_KEY),
                    device = DeviceInfo(
                        appVersion = versionLabel(BuildConfig.VERSION_NAME, BuildConfig.DEBUG),
                        osSdk = Build.VERSION.SDK_INT,
                        locale = java.util.Locale.getDefault().toLanguageTag(),
                    ),
                ).also {
                    try { it.onSessionStart() } catch (_: Throwable) {}
                    signals = it
                }
            } catch (_: Throwable) {
                null
            }
        }
    }

    /** Call from the main Activity's onCreate on a fresh launch: starts the kit's session and sends anything left queued. */
    fun onColdStart(context: Context) {
        engine(context) ?: return
        flushAsync()
    }

    /** The user tapped "Send feedback". False when the question cannot open, so the caller can fall back to email. */
    fun onSettingsFeedback(context: Context): Boolean {
        engine(context) ?: return false
        return request(TRIGGER_SETTINGS, FormFamily.EXIT, Origin.USER_REQUESTED) is PromptResult.Granted
    }

    /** Every outcome (Send, Not now, Don't ask again, tap outside) calls this right after the handle method: sends at once. */
    fun finished(handle: PromptHandle) {
        if (_pending.value === handle) _pending.value = null
        flushAsync()
    }

    private fun request(trigger: String, family: FormFamily, origin: Origin): PromptResult? {
        val e = signals ?: return null
        val r = try { e.requestPrompt(trigger, origin, family, PromptContext()) } catch (_: Throwable) { return null }
        if (r is PromptResult.Granted) {
            _pending.value?.ignore()
            _pending.value = r.handle
        }
        return r
    }

    private fun flushAsync() {
        val e = signals ?: return
        Thread { try { e.flush() } catch (_: Throwable) {} }.apply { isDaemon = true }.start()
    }
}
