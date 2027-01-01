package com.kreativekoala.echonote.diagnostics

/**
 * Times the steps [com.kreativekoala.echonote.EchoNoteApplication.onCreate] runs on the main thread, so a slow start reports
 * which step took the time (fix h-650ec32618, 2026-12-31: a Play ANR at launch whose stack only showed the main thread at the
 * end of onCreate, with no way to tell which of the SDK and preference starts before it was slow).
 *
 * [mark] after each step, [finish] at the end. A slow start is reported exactly once, one of two ways:
 * - [watchdogContext], read from a background thread [SLOW_MS] after onCreate began: while the main thread is still in onCreate
 *   it names the step it is in right now. This covers the launch Android kills for the ANR before onCreate returns.
 * - [slowStartContext] at the end of onCreate, only when the watchdog did not already report.
 * Pure, no Android calls: the clock is passed in. Only fixed step names and millisecond counts are sent.
 */
class StartupSteps(private val clock: () -> Long) {
    private val start = clock()
    private var last = start
    private val steps = ArrayList<Pair<String, Long>>()
    private var finished = false
    private var reported = false

    /** Ends the step called [name] (one of [NAMES]). Main thread. */
    @Synchronized
    fun mark(name: String) {
        val now = clock()
        steps += name to (now - last).coerceAtLeast(0)
        last = now
    }

    /** onCreate returned. Main thread. */
    @Synchronized
    fun finish() { finished = true }

    @get:Synchronized
    val isFinished: Boolean get() = finished

    @get:Synchronized
    val totalMs: Long get() = last - start

    /**
     * Background watchdog, [SLOW_MS] or more after onCreate began: the context naming the step the main thread is in right now
     * (with "stuck"=1), or null when onCreate has finished (the end-of-onCreate report covers it), it is too early, or this start
     * was already reported. A non-null result claims the one report.
     */
    @Synchronized
    fun watchdogContext(beforeOnCreateMs: Long?): Map<String, String>? {
        if (finished || reported) return null
        val now = clock()
        if (now - start < SLOW_MS) return null
        reported = true
        val marked = steps.mapTo(HashSet()) { it.first }
        val current = NAMES.firstOrNull { it !in marked } ?: NAMES.last()
        return context(current, now - last, now - start, beforeOnCreateMs) + ("stuck" to "1")
    }

    /**
     * The failure-report context for a slow start (onCreate's own main-thread time at least [SLOW_MS]), or null; also null when
     * the watchdog already reported this start. [beforeOnCreateMs] = time from the process start to onCreate (bindApplication
     * and the content providers, which run first), or null when unknown. It is sent as information only and never decides
     * slowness: a pre-forked process can report an early start time.
     */
    @Synchronized
    fun slowStartContext(beforeOnCreateMs: Long?): Map<String, String>? {
        if (reported || last - start < SLOW_MS) return null
        val slowest = steps.maxByOrNull { it.second } ?: return null
        reported = true
        return context(slowest.first, slowest.second, last - start, beforeOnCreateMs)
    }

    private fun context(step: String, stepMs: Long, totalMs: Long, beforeOnCreateMs: Long?): Map<String, String> {
        val ctx = linkedMapOf(
            "thread" to "main",
            "step" to step,
            "step_ms" to stepMs.toString(),
            "total_ms" to totalMs.toString(),
            "steps" to stepsSummary(),
        )
        beforeOnCreateMs?.takeIf { it in 0..MAX_BEFORE_MS }?.let { ctx["pre_ms"] = it.toString() }
        return ctx
    }

    /** "facebook=900,hilt=300,...": the finished steps of at least [STEP_FLOOR_MS], slowest first, at most [MAX_STEPS]. */
    @Synchronized
    internal fun stepsSummary(): String = steps.filter { it.second >= STEP_FLOOR_MS }
        .sortedByDescending { it.second }
        .take(MAX_STEPS)
        .joinToString(",") { "${it.first}=${it.second}" }

    companion object {
        /** Main-thread time in onCreate that counts as slow. Android vitals calls a 5 s cold start excessive. */
        const val SLOW_MS = 2_000L
        const val STEP_FLOOR_MS = 20L
        const val MAX_STEPS = 8
        /** A process start time further back than this is not this launch (a reused process); leave it out. */
        const val MAX_BEFORE_MS = 120_000L

        /** The step names [EchoNoteApplication] uses, in the order it runs them. The sanitizer sends no other name. */
        val NAMES: Set<String> = linkedSetOf(
            "hilt", "reporter", "firebase", "funnel", "language_funnel", "lifecycle", "tiktok", "facebook", "ratingkit",
            "update", "enjoy", "session_trail", "counters", "feature_events", "notices", "open_count", "background_jobs",
        )

        private val SUMMARY = Regex("[a-z_]{1,20}=\\d{1,7}(?:,[a-z_]{1,20}=\\d{1,7}){0,${MAX_STEPS - 1}}")

        /** For [FailureSanitizer]: a steps summary made only of known names and numbers. */
        fun isSummary(value: String): Boolean =
            value.isEmpty() || (SUMMARY.matches(value) && value.split(',').all { it.substringBefore('=') in NAMES })
    }
}
