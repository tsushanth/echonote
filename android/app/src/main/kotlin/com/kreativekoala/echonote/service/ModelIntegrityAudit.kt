package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.diagnostics.FailureReporter
import com.kreativekoala.echonote.diagnostics.ReportFlow
import com.kreativekoala.echonote.diagnostics.ReportReason
import com.kreativekoala.echonote.modeldl.ResumableDownloader
import java.io.File
import java.io.IOException
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * Models downloaded before hashes were checked end to end sit on users' phones, and [ModelDownloader.isReady] only
 * compares sizes. This hashes each such file once, in the background at low priority, and records the result in a small
 * ledger. It never deletes or replaces anything: a file that fails is reported (as "model.verify", checksum_mismatch)
 * and left alone, because a model that is the right size is far more likely to load than not, and deleting it would send
 * the user into a 100-400 MB re-download. Policy: record only, decide later from the numbers.
 */
object ModelIntegrityAudit {
    private val inFlight: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Starts [audit] on a background thread unless one is already running or every file is already recorded. */
    fun scheduleOnce(ledger: File, dir: File, dirName: String, files: List<ModelFile>) {
        if (!inFlight.add(dirName)) return
        thread(isDaemon = true, name = "model-audit-$dirName", priority = Thread.MIN_PRIORITY) {
            try {
                audit(ledger, dir, dirName, files) { FailureReporter.failure(ReportFlow.MODEL_VERIFY, null, ReportReason.CHECKSUM_MISMATCH, mapOf("model" to dirName)) }
            } catch (_: Exception) {
                // an audit must never hurt the app
            } finally {
                inFlight.remove(dirName)
            }
        }
    }

    /**
     * Hashes every file in [files] that is present at its pinned size and has no ledger entry for this exact pin.
     * Returns the files that did not match. [onMismatch] is called once per such file.
     */
    fun audit(ledger: File, dir: File, dirName: String, files: List<ModelFile>, onMismatch: (ModelFile) -> Unit = {}): List<ModelFile> {
        val record = load(ledger)
        val bad = mutableListOf<ModelFile>()
        var changed = false
        for (spec in files) {
            val f = File(dir, spec.fileName)
            if (!f.exists() || f.length() != spec.sizeBytes) continue
            val key = "$dirName/${spec.fileName}"
            val stamp = "${spec.sha256}:${spec.sizeBytes}"
            val previous = record.getProperty(key)
            if (previous != null && previous.startsWith("$stamp:")) {
                if (previous.endsWith(":mismatch")) bad += spec
                continue
            }
            val ok = ResumableDownloader.sha256Of(f) == spec.sha256
            record.setProperty(key, "$stamp:${if (ok) "ok" else "mismatch"}")
            changed = true
            if (!ok) { bad += spec; onMismatch(spec) }
        }
        if (changed) save(ledger, record)
        return bad
    }

    private fun load(ledger: File): Properties = Properties().also { p ->
        try { if (ledger.exists()) ledger.inputStream().use { p.load(it) } } catch (_: IOException) { /* start fresh */ }
    }

    private fun save(ledger: File, record: Properties) {
        try {
            val tmp = File(ledger.path + ".tmp")
            tmp.outputStream().use { record.store(it, null) }
            ResumableDownloader.moveIntoPlace(tmp, ledger)
        } catch (_: Exception) { /* the next run will simply hash again */ }
    }
}
