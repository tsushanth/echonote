package com.kreativekoala.echonote.diagnostics

/**
 * Times the steps [com.kreativekoala.echonote.EchoNoteApplication.onCreate] runs on the main thread, so a slow start reports
 * which step took the time (fix h-650ec32618, 2026-12-31: a Play ANR at launch whose stack only showed the main thread at the
 * end of onCreate, with no way to tell which of the SDK and preference starts before it was slow).
 *
 * [mark] after each step; [slowStartContext] at the end returns the report context when the start was slow, else null. Pure,
 * no Android calls: the clock and the process start time are passed in. Only fixed step names and millisecond counts are sent.
 */
class StartupSteps(private val clock: () -> Long) {
    private val start = clock()
    private var last = start
    private val steps = ArrayList<Pair<String, Long>>()

    /** Ends the step called [name] (one of [NAMES]). */
    fun mark(name: String) {
        val now = clock()
        steps += name to (now - last).coerceAtLeast(0)
        last = now
    }

    val totalMs: Long get() = last - start

    /**
     * The failure-report context for a slow start (onCreate's own main-thread time at least [SLOW_MS]), or null. [beforeOnCreateMs]
     * = time from the process start to onCreate (bindApplication and the content providers, which run first), or null when
     * unknown. It is sent as information only and never decides slowness: a pre-forked process can report an early start time.
     */
    fun slowStartContext(beforeOnCreateMs: Long?): Map<String, String>? {
        if (totalMs < SLOW_MS) return null
        val before = beforeOnCreateMs?.takeIf { it in 0..MAX_BEFORE_MS }
        val slowest = steps.maxByOrNull { it.second } ?: return null
        val ctx = linkedMapOf(
            "thread" to "main",
            "step" to slowest.first,
            "step_ms" to slowest.second.toString(),
            "total_ms" to totalMs.toString(),
            "steps" to stepsSummary(),
        )
        if (before != null) ctx["pre_ms"] = before.toString()
        return ctx
    }

    /** "facebook=900,hilt=300,...": the steps of at least [STEP_FLOOR_MS], slowest first, at most [MAX_STEPS]. */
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

        /** The step names [EchoNoteApplication] uses. The sanitizer sends no other name. */
        val NAMES: Set<String> = setOf(
            "hilt", "reporter", "firebase", "funnel", "language_funnel", "lifecycle", "tiktok", "facebook", "ratingkit",
            "update", "enjoy", "session_trail", "counters", "feature_events", "notices", "open_count", "background_jobs",
        )

        private val SUMMARY = Regex("[a-z_]{1,20}=\\d{1,7}(?:,[a-z_]{1,20}=\\d{1,7}){0,${MAX_STEPS - 1}}")

        /** For [FailureSanitizer]: a steps summary made only of known names and numbers. */
        fun isSummary(value: String): Boolean =
            value.isEmpty() || (SUMMARY.matches(value) && value.split(',').all { it.substringBefore('=') in NAMES })
    }
}
