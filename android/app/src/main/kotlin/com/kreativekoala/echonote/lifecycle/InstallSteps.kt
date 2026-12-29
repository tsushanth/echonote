package com.kreativekoala.echonote.lifecycle

import org.json.JSONObject

/**
 * Outcome steps tied to the install id (owner 2026-12-29: "add an install/session id to those counters, so future cases can be
 * tied to a person").
 *
 * The daily counters (feedback/FeatureEvents, the question counters) stay id-free. Next to them, while the person has the
 * optional usage record on (the same consent under which the heartbeat already carries the random install id), each outcome is
 * also sent once as a step row with that id: POST {base}/v1/task `{"app","iid","ev":"step","step","ver"}`, stored in
 * app_lifecycle.ui_steps (install_id, step, app_version, created_at). Step names are short fixed codes only, built from the
 * closed label sets of the funnel; no text, no file names. Nothing is sent without that consent.
 *
 * Codes (at most 24 characters, [a-z0-9_]):
 *  - `ls_<engine>`   live words shown            - `lf_<reason>`  live words stopped      - `lu_<reason>`  live words unavailable
 *  - `lst_<engine>`  live session started        - `lnw_<engine>` live engine heard speech but gave no words
 *  - `mds_<engine>` / `mdd_<engine>` / `mdf_<code>`   a model download started / finished / failed (any engine, background or not)
 *  - `pr_<trigger>`  a question was shown (e.g. `pr_model_download_failed`)
 */
object InstallSteps {
    private val ALLOWED = Regex("^[a-z0-9_]{1,24}$")

    /** [prefix] + [label] cleaned to the server's step format, or null when nothing usable is left. */
    fun name(prefix: String, label: String): String? {
        val raw = (prefix + label).lowercase().replace(Regex("[^a-z0-9_]"), "_").take(24)
        return raw.takeIf { ALLOWED.matches(it) }
    }

    val KEYS = setOf("app", "iid", "ev", "step", "ver")

    fun body(installId: String, step: String, appVersion: String): String? {
        if (installId.isBlank() || !ALLOWED.matches(step)) return null
        return JSONObject().put("app", HeartbeatPayload.APP).put("iid", installId).put("ev", "step").put("step", step)
            .put("ver", appVersion.take(32)).toString()
    }

    // ---- call sites (all no-ops unless the usage record is on) -----------------------------------------------------------

    fun liveShown(engine: String) = send("ls_", engine)
    fun liveStarted(engine: String) = send("lst_", engine)
    fun liveFailed(reason: String) = send("lf_", reason)
    fun liveUnavailable(reason: String) = send("lu_", reason)
    fun liveNoWords(engine: String) = send("lnw_", engine)
    fun modelDownloadStarted(engine: String) = send("mds_", engine)
    fun modelDownloadDone(engine: String) = send("mdd_", engine)
    fun modelDownloadFailed(code: String) = send("mdf_", code)
    fun promptShown(trigger: String) = send("pr_", trigger)

    private fun send(prefix: String, label: String) {
        try { name(prefix, label)?.let { LifecycleReporter.step(it) } } catch (_: Throwable) {}
    }
}
