package com.kreativekoala.echonote.lifecycle

import java.io.File
import java.io.IOException
import javax.xml.parsers.DocumentBuilderFactory
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

class DataDeletionTest {
    private val iid = "11111111-1111-4111-8111-111111111111"
    private val base = "https://x.supabase.co/functions/v1/lifecycle"

    private class FakePoster(var code: Int = 200, var throwIo: Boolean = false) : HttpPoster {
        val calls = ArrayList<Triple<String, Map<String, String>, String>>()
        override fun post(url: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Int): Int {
            calls += Triple(url, headers, String(body))
            if (throwIo) throw IOException("offline")
            return code
        }
    }

    @Test fun deletePostsTheAppAndInstallIdToTheDeletePathWithTheKey() {
        val p = FakePoster(200)
        assertEquals(SendOutcome.SENT, LifecycleSender("$base/", "key-12345678", p).delete(LifecycleDeletion.requestBody(iid)))
        val (url, headers, body) = p.calls.single()
        assertEquals("$base/v1/delete", url); assertEquals("key-12345678", headers["X-Report-Key"])
        val o = JSONObject(body)
        assertEquals(setOf("app", "iid"), o.keys().asSequence().toSet()); assertEquals("clearvoice", o.getString("app")); assertEquals(iid, o.getString("iid"))
    }

    @Test fun captureSwitchesOffOnlyAfterTheServerConfirmsWithA2xx() {
        var stopped = 0
        fun run(p: FakePoster) = LifecycleDeletion.deleteMyData(true, iid, { LifecycleSender(base, "key-12345678", p).delete(it) }) { stopped++ }
        assertEquals(DeleteOutcome.DELETED, run(FakePoster(200)))
        assertEquals(1, stopped)
        for (code in listOf(400, 403, 404, 410, 413, 429, 500, 503)) assertEquals("$code", DeleteOutcome.FAILED, run(FakePoster(code)))
        assertEquals(DeleteOutcome.FAILED, run(FakePoster(throwIo = true)))
        assertEquals("a failed delete must leave capture on so the person can retry", 1, stopped)
        assertEquals(DeleteOutcome.FAILED, LifecycleDeletion.deleteMyData(true, iid, { throw IllegalStateException("x") }) { stopped++ })
        assertEquals(1, stopped)
    }

    @Test fun deletingTwiceIsFineForTheClientTheSecondAnswerIsAlsoASuccess() {
        val p = FakePoster(200)
        repeat(2) { assertEquals(DeleteOutcome.DELETED, LifecycleDeletion.deleteMyData(true, iid, { LifecycleSender(base, "key-12345678", p).delete(it) }) {}) }
    }

    @Test fun nothingToDeleteWhileCaptureIsOffOrThereIsNoIdAndNoRequestIsMade() {
        val p = FakePoster(); var stopped = 0
        val send = { b: String -> LifecycleSender(base, "key-12345678", p).delete(b) }
        assertEquals(DeleteOutcome.FAILED, LifecycleDeletion.deleteMyData(false, iid, send) { stopped++ })
        assertEquals(DeleteOutcome.FAILED, LifecycleDeletion.deleteMyData(true, null, send) { stopped++ })
        assertEquals(DeleteOutcome.FAILED, LifecycleDeletion.deleteMyData(true, "", send) { stopped++ })
        assertTrue(p.calls.isEmpty()); assertEquals(0, stopped)
        assertEquals(SendOutcome.REJECTED, LifecycleSender("", "k", p).delete("{}")); assertTrue(p.calls.isEmpty())
    }

    @Test fun a410MeansTheInstallWasDeletedOnAHeartbeatOrAnAnswer() {
        assertEquals(SendOutcome.DELETED, LifecycleSender(base, "k", FakePoster(410)).heartbeat("{}"))
        assertEquals(SendOutcome.DELETED, LifecycleSender(base, "k", FakePoster(410)).signal("{}"))
        assertEquals(SendOutcome.REJECTED, LifecycleSender(base, "k", FakePoster(403)).signal("{}"))
    }

    @Test fun heartbeatOutcomesSentAndFailedKeepTheirBackOffA410StopsCaptureAndLeavesTheBackOffAlone() {
        val r = LifecycleRecorder(InMemoryLifecycleStore()) { iid }
        r.installId()
        var stopped = 0
        val day = 20_000L * 86_400_000L
        LifecycleDeletion.afterHeartbeat(SendOutcome.RETRY_LATER, r, day) { stopped++ }
        assertEquals(1, r.snapshot().failures); assertEquals(0, stopped)
        LifecycleDeletion.afterHeartbeat(SendOutcome.SENT, r, day) { stopped++ }
        assertEquals(0, r.snapshot().failures); assertEquals(0, stopped)
        LifecycleDeletion.afterHeartbeat(SendOutcome.REJECTED, r, day) { stopped++ }
        assertEquals(1, r.snapshot().failures); assertEquals(0, stopped)
        LifecycleDeletion.afterHeartbeat(SendOutcome.DELETED, r, day) { stopped++ }
        assertEquals(1, stopped)
    }

    @Test fun theDeleteRequestBodyCarriesNothingButTheAppAndTheInstallId() {
        val b = LifecycleDeletion.requestBody(iid)
        assertTrue(b.length < 120); assertFalse(b.contains("model"))
    }

    private fun appFile(path: String): File =
        listOf(File(path), File("app/$path"), File("android/app/$path")).firstOrNull { it.exists() } ?: error("cannot find $path")

    @Test fun theManifestAllowsTheBootPermissionOwnerDecision20261211() {
        val manifest = appFile("src/main/AndroidManifest.xml").readText()
        assertTrue(Regex("""<uses-permission\s+android:name="android\.permission\.RECEIVE_BOOT_COMPLETED"\s*/>""").containsMatchIn(manifest))
        assertFalse(Regex("""RECEIVE_BOOT_COMPLETED"\s+tools:node="remove"""").containsMatchIn(manifest))
    }

    @Test fun everyShippedLanguageHasTheDeleteStringsWithTheInstallIdPlaceholder() {
        val keys = listOf("lifecycle_delete_title", "lifecycle_delete_subtitle", "lifecycle_delete_id", "lifecycle_delete_confirm_title",
            "lifecycle_delete_confirm_body", "lifecycle_delete_confirm_ok", "lifecycle_delete_cancel", "lifecycle_delete_done", "lifecycle_delete_failed")
        val dirs = appFile("src/main/res").listFiles { f -> f.isDirectory && (f.name == "values" || f.name.startsWith("values-")) && File(f, "strings_lifecycle.xml").exists() }!!
        assertTrue("expected the base and many locales, found ${dirs.size}", dirs.size >= 70)
        for (d in dirs) {
            val root = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(File(d, "strings_lifecycle.xml")).documentElement
            val list = root.getElementsByTagName("string")
            val m = (0 until list.length).map { list.item(it) as Element }.associate { it.getAttribute("name") to it.textContent }
            for (k in keys) assertTrue("${d.name} missing $k", !m[k].isNullOrBlank())
            assertTrue("${d.name} id placeholder", m["lifecycle_delete_id"]!!.contains("%1\$s"))
            assertTrue("${d.name} body placeholder", m["lifecycle_delete_confirm_body"]!!.contains("%1\$s"))
        }
    }
}
