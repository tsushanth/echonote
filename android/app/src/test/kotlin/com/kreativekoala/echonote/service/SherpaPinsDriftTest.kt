package com.kreativekoala.echonote.service

import com.kreativekoala.echonote.data.model.TranscriptionLanguage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The pins in Kotlin must equal the tracked pin files the generator reads (tools/asr-bench/pins). Regenerating from stale
 * inputs once already would have restored a pin that upstream had replaced (the Starling archive, 2026-11-23); this fails first.
 */
class SherpaPinsDriftTest {
    private val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "tools/asr-bench/pins/sherpa_pins.json").exists() }
    private val sherpa = JSONObject(File(root, "tools/asr-bench/pins/sherpa_pins.json").readText())
    private val vosk = JSONObject(File(root, "tools/asr-bench/pins/vosk_pins.json").readText())

    @Test fun everyArchivePinMatchesTheTrackedFileAndViceVersa() {
        val kotlin = AsrEngine.entries.mapNotNull { SherpaModels.forEngine(it)?.archive }.associateBy { it.url }
        val tracked = sherpa.getJSONObject("archives")
        val jsonUrls = tracked.keys().asSequence().map { tracked.getJSONObject(it).getString("url") }.toSet()
        assertEquals("an archive exists on only one side", jsonUrls, kotlin.keys)
        for (name in tracked.keys()) {
            val j = tracked.getJSONObject(name)
            val k = kotlin.getValue(j.getString("url"))
            assertEquals("$name size", j.getLong("size"), k.sizeBytes)
            assertEquals("$name sha256", j.getString("sha256"), k.sha256)
            val members = j.getJSONObject("files")
            assertEquals("$name members", members.keys().asSequence().toSet(), k.files.map { it.archiveName ?: it.fileName }.toSet())
            for (f in k.files) {
                val m = members.getJSONArray(f.archiveName ?: f.fileName)
                assertEquals("$name/${f.fileName} size", m.getLong(0), f.sizeBytes)
                assertEquals("$name/${f.fileName} sha256", m.getString(1), f.sha256)
            }
        }
    }

    @Test fun theStarlingArchivePinSurvivesRegeneration() {
        // the re-uploaded archive (2026-11-23); the previous pin was 258,999,581 / 28044b67...
        assertEquals(259_067_783L, SherpaModelPins.STARLING.sizeBytes)
        assertTrue(SherpaModelPins.STARLING.sha256.startsWith("b2365f52"))
        assertEquals(259_067_783L, sherpa.getJSONObject("archives").getJSONObject("sherpa-onnx-streaming-zipformer-ar_en_id_ja_ru_th_vi_zh-2025-02-10").getLong("size"))
    }

    @Test fun singleFilePinsMatchTheTrackedFile() {
        val kotlin = listOf(SherpaModels.WHISPER_SMALL to SherpaModels.WHISPER_SMALL_DIR, SherpaModels.SENSE_VOICE to SherpaModels.SENSE_VOICE_DIR, SherpaModels.DIARIZATION to SherpaModels.DIARIZATION_DIR)
            .flatMap { (files, dir) -> files.map { Triple(dir, it.fileName, it) } }
        val tracked = sherpa.getJSONArray("single_files")
        assertEquals(kotlin.size, tracked.length())
        for (i in 0 until tracked.length()) {
            val j = tracked.getJSONObject(i)
            val (dir, name, f) = kotlin.single { it.first == j.getString("dir") && it.second == j.getString("fileName") }
            assertEquals("$dir/$name url", j.getString("url"), f.url)
            assertEquals("$dir/$name size", j.getLong("size"), f.sizeBytes)
            assertEquals("$dir/$name sha256", j.getString("sha256"), f.sha256)
        }
    }

    @Test fun everyVoskZipPinMatchesTheTrackedFile() {
        val zips = vosk.getJSONObject("zips")
        val kotlin = TranscriptionLanguage.entries.mapNotNull { it.vosk }.associateBy { it.zipName }
        assertEquals(zips.keys().asSequence().toSet(), kotlin.keys)
        for ((name, pack) in kotlin) {
            assertEquals("$name size", zips.getJSONObject(name).getLong("size"), pack.sizeBytes)
            assertEquals("$name sha256", zips.getJSONObject(name).getString("sha256"), pack.sha256)
        }
        assertEquals(21, kotlin.size)
    }

    @Test fun theGeneratedFileSaysWhereItCameFrom() {
        val kt = File(root, "android/app/src/main/kotlin/com/kreativekoala/echonote/service/SherpaModelPins.kt").readText()
        assertTrue(kt.contains("tools/asr-bench/pins/sherpa_pins.json"))
        assertTrue("the 2026-11-28 Starling note must live in the generator input, not only in the Kotlin", kt.contains("2026-11-28") && sherpa.getJSONArray("header_notes").toString().contains("Starling"))
    }
}
