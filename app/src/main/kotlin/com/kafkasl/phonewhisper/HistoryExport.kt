package com.kafkasl.phonewhisper

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Writes History into one ZIP file (Isaac, 2026-12-13: save every dictation with its audio and text).
 *
 * Entries are numbered oldest first. Each one gets `NNNN_<date>_<time>.txt` with its exact text (only
 * when it has text) and `NNNN_<date>_<time>.<ogg|wav>` with the saved recording's original bytes (only
 * when the phone still has it). `index.json` and `index.csv` (UTF-8) list every entry, including ones
 * that were not typed or have no recording, with its time, text, error and file names. Nothing is
 * made up: an entry without text gets no text file, and a recording that is gone is marked "missing".
 */
object HistoryExport {
    const val FORMAT = "word-for-word-history"

    class Cancelled : Exception("Export stopped")

    data class Counts(
        /** Every entry in the file. */
        val entries: Int,
        /** Entries with typed text (each has a .txt file). */
        val withText: Int,
        /** Entries that were never typed (no text; their error is in the index). */
        val notTyped: Int,
        /** Recordings written into the file. */
        val audio: Int,
        /** Entries that never kept a recording. */
        val noAudio: Int,
        /** Entries whose recording was saved once but is no longer on the phone. */
        val audioMissing: Int,
    )

    private fun stamp(time: Long, zone: TimeZone) =
        SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).apply { timeZone = zone }.format(Date(time))

    private fun iso(time: Long, zone: TimeZone) =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).apply { timeZone = zone }.format(Date(time))

    /** The recording's own extension when it is a plain short one (ogg, wav), else "audio". */
    private fun extension(name: String): String =
        name.substringAfterLast('.', "").lowercase(Locale.US).takeIf { it.matches(Regex("[a-z0-9]{1,5}")) } ?: "audio"

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /**
     * Writes [entries] (newest first, as History keeps them) to [out] as a ZIP and returns the counts.
     * [openAudio] opens an entry's saved recording, or returns null when it isn't there. Checks
     * [cancelled] between entries and while copying, throwing [Cancelled]; [progress] gets the number
     * of entries written so far and [copied] the recording bytes written so far. Does not close [out].
     */
    fun write(
        entries: List<HistoryStore.Entry>,
        openAudio: (HistoryStore.Entry) -> InputStream?,
        out: OutputStream,
        zone: TimeZone = TimeZone.getDefault(),
        exportedAt: Long = System.currentTimeMillis(),
        cancelled: () -> Boolean = { false },
        progress: (Int) -> Unit = {},
        copied: (Long) -> Unit = {},
    ): Counts {
        val ordered = entries.reversed()
        val width = maxOf(4, ordered.size.toString().length)
        val zip = ZipOutputStream(out) // Names are written in UTF-8.
        val index = JSONArray()
        val csv = StringBuilder("﻿") // Lets Excel read the UTF-8 file correctly.
        csv.append("number,time,time_ms,text_file,audio_file,audio_status,audio_sha256,model,error,text\r\n")
        var withText = 0; var notTyped = 0; var audio = 0; var noAudio = 0; var missing = 0
        val buf = ByteArray(64 * 1024)
        var total = 0L

        fun check() { if (cancelled()) throw Cancelled() }

        ordered.forEachIndexed { i, e ->
            check()
            val number = (i + 1).toString().padStart(width, '0')
            val base = "${number}_${stamp(e.time, zone)}"

            var textFile: String? = null
            if (e.text.isNotEmpty()) {
                textFile = "$base.txt"
                zip.setLevel(Deflater.DEFAULT_COMPRESSION)
                zip.putNextEntry(ZipEntry(textFile).apply { time = e.time })
                zip.write(e.text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                withText++
            } else notTyped++

            var audioFile: String? = null
            var sha: String? = null
            var size = 0L
            val status: String
            if (e.audio == null) {
                status = "none"; noAudio++
            } else {
                val input = try { openAudio(e) } catch (_: Exception) { null }
                input?.use { src ->
                    val ext = extension(e.audio)
                    val name = "$base.$ext"
                    // Ogg Opus is already compressed; store it as is instead of spending time on it.
                    zip.setLevel(if (ext == "ogg") Deflater.NO_COMPRESSION else Deflater.DEFAULT_COMPRESSION)
                    zip.putNextEntry(ZipEntry(name).apply { time = e.time })
                    val digest = MessageDigest.getInstance("SHA-256")
                    while (true) {
                        check()
                        val n = src.read(buf)
                        if (n < 0) break
                        zip.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        size += n
                        total += n
                        copied(total)
                    }
                    zip.closeEntry()
                    sha = hex(digest.digest())
                    audioFile = name
                }
                status = if (audioFile != null) { audio++; "included" } else { missing++; "missing" }
            }

            index.put(JSONObject()
                .put("number", i + 1)
                .put("time", iso(e.time, zone))
                .put("time_ms", e.time)
                .put("text", e.text)
                .put("model", e.model)
                .put("error", e.error ?: JSONObject.NULL)
                .put("text_file", textFile ?: JSONObject.NULL)
                .put("audio_file", audioFile ?: JSONObject.NULL)
                .put("audio_status", status)
                .put("audio_bytes", if (audioFile != null) size else JSONObject.NULL)
                .put("audio_sha256", sha ?: JSONObject.NULL))
            csv.append(listOf((i + 1).toString(), iso(e.time, zone), e.time.toString(), textFile ?: "",
                audioFile ?: "", status, sha ?: "", e.model, e.error ?: "", e.text).joinToString(",") { csvField(it) })
                .append("\r\n")
            progress(i + 1)
        }
        check()

        val counts = Counts(ordered.size, withText, notTyped, audio, noAudio, missing)
        val root = JSONObject()
            .put("format", FORMAT)
            .put("version", 1)
            .put("exported_at", iso(exportedAt, zone))
            .put("counts", JSONObject()
                .put("entries", counts.entries).put("with_text", counts.withText).put("not_typed", counts.notTyped)
                .put("audio_included", counts.audio).put("no_audio", counts.noAudio).put("audio_missing", counts.audioMissing))
            .put("entries", index)
        zip.setLevel(Deflater.DEFAULT_COMPRESSION)
        zip.putNextEntry(ZipEntry("index.json").apply { time = exportedAt })
        zip.write(root.toString(2).toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("index.csv").apply { time = exportedAt })
        zip.write(csv.toString().toByteArray(Charsets.UTF_8))
        zip.closeEntry()
        zip.finish()
        return counts
    }

    private fun csvField(s: String) =
        if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s

    /** Opens an entry's recording from the app's audio folder, or null when it isn't there. */
    fun opener(audioDir: File): (HistoryStore.Entry) -> InputStream? = { e ->
        e.audio?.let { File(audioDir, it) }?.takeIf { it.isFile }?.let { f ->
            try { f.inputStream() } catch (_: Exception) { null }
        }
    }

    /** The file name the person is offered, for example "Word for Word history 2026-12-13 10.15.30.zip". */
    fun fileName(now: Long = System.currentTimeMillis()) =
        "Word for Word history " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date(now)) + ".zip"
}
