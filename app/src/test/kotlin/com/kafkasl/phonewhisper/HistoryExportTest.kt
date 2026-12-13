package com.kafkasl.phonewhisper

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.TimeZone
import java.util.zip.ZipInputStream
import kotlin.random.Random

class HistoryExportTest {
    private val utc = TimeZone.getTimeZone("UTC")
    private val t = 1_765_600_000_000L // 2025-12-13 04:26:40 UTC

    private fun bytes(seed: Int, size: Int) = Random(seed).nextBytes(size)
    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun unzip(zip: ByteArray): LinkedHashMap<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip), Charsets.UTF_8).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                assertFalse("duplicate ${e.name}", out.containsKey(e.name))
                out[e.name] = z.readBytes()
            }
        }
        return out
    }

    // Newest first, as History keeps them. Two entries share a time, like two quick saves.
    private val ogg1 = bytes(1, 200_000)
    private val ogg2 = bytes(2, 70_001)
    private val wav = bytes(3, 4_444)
    private val entries = listOf(
        HistoryStore.Entry(t + 5000, "", "mai", audio = "${t + 5000}.wav", error = "No connection"),
        HistoryStore.Entry(t + 4000, "Lost audio", "mai", audio = "${t + 4000}.ogg"),
        HistoryStore.Entry(t + 3000, "Grüße, \"quoted\"\nsecond line ✓ 日本語 😀", "gpt", audio = "a.ogg"),
        HistoryStore.Entry(t + 3000, "Same second, text only", "gpt"),
        HistoryStore.Entry(t, "Oldest, with audio", "mai", audio = "b.ogg"),
    )
    private val files = mapOf("${t + 5000}.wav" to wav, "a.ogg" to ogg1, "b.ogg" to ogg2)
    private val open: (HistoryStore.Entry) -> InputStream? = { e -> files[e.audio]?.let { ByteArrayInputStream(it) } }

    @Test fun everyEntryKeepsItsTextAudioAndTime() {
        val out = ByteArrayOutputStream()
        val progress = mutableListOf<Int>()
        var copied = 0L
        val counts = HistoryExport.write(entries, open, out, utc, exportedAt = t + 9000, progress = { progress += it },
            copied = { copied = it })
        assertEquals(HistoryExport.Counts(entries = 5, withText = 4, notTyped = 1, audio = 3, noAudio = 1, audioMissing = 1), counts)
        assertEquals(listOf(1, 2, 3, 4, 5), progress)
        assertEquals((ogg1.size + ogg2.size + wav.size).toLong(), copied)

        val zip = unzip(out.toByteArray())
        assertEquals(setOf(
            "0001_2025-12-13_04-26-40.txt", "0001_2025-12-13_04-26-40.ogg",
            "0002_2025-12-13_04-26-43.txt",
            "0003_2025-12-13_04-26-43.txt", "0003_2025-12-13_04-26-43.ogg",
            "0004_2025-12-13_04-26-44.txt",
            "0005_2025-12-13_04-26-45.wav",
            "index.json", "index.csv"), zip.keys)
        assertArrayEquals(ogg2, zip["0001_2025-12-13_04-26-40.ogg"])
        assertArrayEquals(ogg1, zip["0003_2025-12-13_04-26-43.ogg"])
        assertArrayEquals(wav, zip["0005_2025-12-13_04-26-45.wav"])
        assertEquals(entries[2].text, String(zip["0003_2025-12-13_04-26-43.txt"]!!, Charsets.UTF_8))
        assertEquals("Same second, text only", String(zip["0002_2025-12-13_04-26-43.txt"]!!, Charsets.UTF_8))

        val index = JSONObject(String(zip["index.json"]!!, Charsets.UTF_8))
        assertEquals(HistoryExport.FORMAT, index.getString("format"))
        assertEquals(3, index.getJSONObject("counts").getInt("audio_included"))
        val rows = index.getJSONArray("entries")
        assertEquals(5, rows.length())
        val oldest = rows.getJSONObject(0)
        assertEquals(t, oldest.getLong("time_ms"))
        assertEquals("2025-12-13T04:26:40.000Z", oldest.getString("time"))
        assertEquals(sha(ogg2), oldest.getString("audio_sha256"))
        assertEquals(ogg2.size.toLong(), oldest.getLong("audio_bytes"))
        val unicode = rows.getJSONObject(2)
        assertEquals(entries[2].text, unicode.getString("text"))
        assertEquals("included", unicode.getString("audio_status"))
        val textOnly = rows.getJSONObject(1)
        assertEquals("none", textOnly.getString("audio_status"))
        assertTrue(textOnly.isNull("audio_file"))
        val lost = rows.getJSONObject(3)
        assertEquals("missing", lost.getString("audio_status"))
        assertTrue(lost.isNull("audio_file"))
        assertEquals("0004_2025-12-13_04-26-44.txt", lost.getString("text_file"))
        val failed = rows.getJSONObject(4)
        assertTrue(failed.isNull("text_file"))
        assertEquals("No connection", failed.getString("error"))
        assertEquals("0005_2025-12-13_04-26-45.wav", failed.getString("audio_file"))

        val csv = String(zip["index.csv"]!!, Charsets.UTF_8)
        assertTrue(csv.startsWith("﻿number,time,time_ms,text_file,audio_file,audio_status,audio_sha256,model,error,text\r\n"))
        // The multi-line text with quotes stays in one quoted field.
        assertTrue(csv.contains("\"Grüße, \"\"quoted\"\"\nsecond line ✓ 日本語 😀\""))
        assertTrue(csv.contains(",missing,,mai,,Lost audio\r\n"))
    }

    @Test fun emptyHistoryStillMakesAValidFile() {
        val out = ByteArrayOutputStream()
        val counts = HistoryExport.write(emptyList(), open, out, utc)
        assertEquals(0, counts.entries)
        assertEquals(setOf("index.json", "index.csv"), unzip(out.toByteArray()).keys)
    }

    @Test fun manyEntriesGetWiderUniqueNumbers() {
        val many = (0 until 10_001).map { HistoryStore.Entry(t, "e$it", "m") }
        val out = ByteArrayOutputStream()
        HistoryExport.write(many, open, out, utc)
        val names = unzip(out.toByteArray()).keys
        assertEquals(10_003, names.size)
        assertTrue("00001_2025-12-13_04-26-40.txt" in names)
        assertTrue("10001_2025-12-13_04-26-40.txt" in names)
    }

    @Test fun cancelStopsBetweenEntriesAndWhileCopying() {
        var calls = 0
        try {
            HistoryExport.write(entries, open, ByteArrayOutputStream(), utc, cancelled = { ++calls > 2 })
            fail("expected Cancelled")
        } catch (_: HistoryExport.Cancelled) {}
        // Cancelling in the middle of a long recording stops inside the copy.
        val endless = object : InputStream() { override fun read() = 0; override fun read(b: ByteArray, o: Int, l: Int) = l }
        var reads = 0
        try {
            HistoryExport.write(listOf(HistoryStore.Entry(t, "x", "m", audio = "big.ogg")), { endless },
                ByteArrayOutputStream(), utc, cancelled = { ++reads > 50 })
            fail("expected Cancelled")
        } catch (_: HistoryExport.Cancelled) {}
    }

    @Test fun writeFailuresAreNotHidden() {
        val full = object : OutputStream() {
            var n = 0
            override fun write(b: Int) { if (++n > 1000) throw IOException("No space left") }
        }
        try {
            HistoryExport.write(entries, open, full, utc)
            fail("expected IOException")
        } catch (e: IOException) {
            assertEquals("No space left", e.message)
        }
    }

    @Test fun anUnreadableRecordingCountsAsMissing() {
        val counts = HistoryExport.write(listOf(HistoryStore.Entry(t, "x", "m", audio = "gone.ogg")),
            { throw SecurityException("no") }, ByteArrayOutputStream(), utc)
        assertEquals(1, counts.audioMissing)
        assertEquals(0, counts.audio)
    }

    @Test fun openerReadsOnlyFilesThatExist() {
        val dir = kotlin.io.path.createTempDirectory("audio").toFile()
        try {
            java.io.File(dir, "1.ogg").writeBytes(ogg2)
            val opener = HistoryExport.opener(dir)
            assertArrayEquals(ogg2, opener(HistoryStore.Entry(1, "", "m", audio = "1.ogg"))!!.use { it.readBytes() })
            assertEquals(null, opener(HistoryStore.Entry(2, "", "m", audio = "2.ogg")))
            assertEquals(null, opener(HistoryStore.Entry(3, "", "m")))
        } finally { dir.deleteRecursively() }
    }
}
