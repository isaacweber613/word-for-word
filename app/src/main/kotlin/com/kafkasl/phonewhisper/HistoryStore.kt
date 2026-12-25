package com.kafkasl.phonewhisper

import android.content.Context
import android.util.Log
import androidx.lifecycle.MutableLiveData
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File

/**
 * Saved transcriptions, newest first, in a private file inside the app.
 * By default anything older than 24 hours is deleted; the "Keep history forever"
 * setting (pref "keep_history_forever") turns that off.
 *
 * An entry can also keep its recording ([Entry.audio], a file in `filesDir/audio`). A recording
 * that couldn't be typed (no key, no connection, server down) is always kept, with [Entry.error]
 * saying why, so the person still has what they said (Isaac, 2026-11-24). With "Always save
 * audio" (pref [ALWAYS_SAVE_AUDIO]) every typed recording keeps its audio too.
 */
object HistoryStore {
    /** [text] is empty and [error] says why when the recording couldn't be typed. */
    data class Entry(val time: Long, val text: String, val model: String, val audio: String? = null, val error: String? = null,
                     /** A shared file's speakers ([Speakers.Labels.toJson]), so they can be named later. */
                     val speakers: String? = null)

    const val ALWAYS_SAVE_AUDIO = "always_save_audio"
    private const val TAG = "PhoneWhisper"
    private const val FILE = "history.json"
    private const val ASIDE = "history-unreadable-"
    private const val DAY_MS = 24L * 60 * 60 * 1000
    private val lock = Any()

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)
    fun audioDir(ctx: Context) = File(ctx.filesDir, "audio")
    fun audioFile(ctx: Context, entry: Entry) = entry.audio?.let { File(audioDir(ctx), it) }?.takeIf { it.exists() }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE)
    private fun keepForever(ctx: Context) = prefs(ctx).getBoolean("keep_history_forever", false)
    fun alwaysSaveAudio(ctx: Context) = prefs(ctx).getBoolean(ALWAYS_SAVE_AUDIO, false)

    /**
     * What History holds. An unreadable file must never pass for an empty History, because the next [write] would
     * replace every entry in it. When the storage can't read the file now, this throws and the file stays as it is.
     * A file that isn't valid History is put aside under another name, and a new History starts.
     */
    private fun read(ctx: Context): MutableList<Entry> {
        val file = file(ctx)
        if (!file.exists()) return mutableListOf()
        val json = file.readText()
        return try {
            val arr = JSONArray(json)
            MutableList(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Entry(o.getLong("time"), o.getString("text"), o.optString("model"),
                    o.optString("audio").ifEmpty { null }, o.optString("error").ifEmpty { null },
                    o.optJSONObject("speakers")?.toString())
            }
        } catch (e: JSONException) {
            Log.w(TAG, "History isn't readable; keeping its file aside", e)
            var time = System.currentTimeMillis()
            while (File(ctx.filesDir, "$ASIDE$time.json").exists()) time++
            check(file.renameTo(File(ctx.filesDir, "$ASIDE$time.json"))) { "Couldn't put the unreadable history aside" }
            mutableListOf()
        }
    }

    /** Files [read] put aside. */
    private fun aside(ctx: Context) = ctx.filesDir.listFiles { f -> f.name.startsWith(ASIDE) }.orEmpty()

    private fun write(ctx: Context, entries: List<Entry>) {
        val arr = JSONArray()
        entries.forEach {
            arr.put(JSONObject().put("time", it.time).put("text", it.text).put("model", it.model)
                .apply {
                    it.audio?.let { a -> put("audio", a) }; it.error?.let { e -> put("error", e) }
                    it.speakers?.let { s -> put("speakers", JSONObject(s)) }
                })
        }
        val tmp = File(ctx.filesDir, "$FILE.tmp")
        // On the storage before it replaces the old file, so losing power can't leave an empty History.
        java.io.FileOutputStream(tmp).use { it.write(arr.toString().toByteArray()); it.fd.sync() }
        check(tmp.renameTo(file(ctx))) { "Couldn't save history" }
    }

    /** Drops entries older than 24 hours, with their audio, unless the person chose to keep history forever. */
    private fun pruned(ctx: Context, entries: List<Entry>): List<Entry> {
        if (keepForever(ctx)) return entries
        val cutoff = System.currentTimeMillis() - DAY_MS
        val (kept, old) = entries.partition { it.time >= cutoff }
        old.forEach { deleteAudio(ctx, it) }
        // A file put aside holds nothing newer than itself. Its recordings go with it.
        for (gone in aside(ctx)) if (gone.lastModified() < cutoff && gone.delete()) {
            val used = kept.mapNotNull { it.audio }.toSet()
            audioDir(ctx).listFiles().orEmpty().forEach { if (it.lastModified() < cutoff && it.name !in used) it.delete() }
        }
        return kept
    }

    private fun deleteAudio(ctx: Context, entry: Entry) { entry.audio?.let { File(audioDir(ctx), it).delete() } }

    /**
     * Saves [pcm] (16 kHz, 16-bit mono) as a small Ogg Opus file, or WAV on phones older than
     * Android 10. Returns the file name, or null if it couldn't be written. Takes a moment, so
     * call it off the main thread.
     */
    private fun saveAudio(ctx: Context, time: Long, pcm: ByteArray): String? {
        val wav = WavWriter.encode(pcm)
        val ogg = OggOpus.encode(wav)
        return saveAudio(ctx, time, ogg != null) { it.writeBytes(ogg ?: wav) }
    }

    /** The same from a file of PCM, a piece at a time, so a long recording is never whole in memory. */
    private fun saveAudio(ctx: Context, time: Long, pcm: File): String? =
        saveAudio(ctx, time, true) { check(OggOpus.encodeFiles(listOf(pcm), it)) } ?: saveAudio(ctx, time, false) { f ->
            f.outputStream().buffered().use { out ->
                out.write(WavWriter.header(pcm.length()))
                pcm.inputStream().use { it.copyTo(out) }
            }
        }

    private fun saveAudio(ctx: Context, time: Long, ogg: Boolean, write: (File) -> Unit): String? {
        val file = File(audioDir(ctx), "$time." + if (ogg) "ogg" else "wav")
        return try {
            audioDir(ctx).mkdirs()
            write(file)
            file.name
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't save the recording", e)
            file.delete() // Full storage leaves a part of it.
            null
        }
    }

    /** Returns the new entry's time, which [update] uses to find it again. */
    fun add(ctx: Context, text: String, model: String, speakers: JSONObject? = null): Long = synchronized(lock) {
        var time = System.currentTimeMillis()
        val entries = read(ctx)
        // The time is the entry's ID: two shares can finish in the same millisecond.
        while (entries.any { it.time == time }) time++
        entries.add(0, Entry(time, text, model, speakers = speakers?.toString()))
        write(ctx, pruned(ctx, entries))
        time
    }

    /** A long shared recording can finish compressing while History is already open. */
    internal val audioReady = MutableLiveData<Long>()

    /** Takes ownership of the temporary decoded files. A deleted entry must never reappear. */
    internal fun attachSharedAudio(ctx: Context, time: Long, files: List<File>) {
        var temp: File? = null
        try {
            if (!alwaysSaveAudio(ctx)) return
            val output = File.createTempFile("recording", null, ctx.cacheDir).also { temp = it }
            val ogg = OggOpus.encodeFiles(files, output)
            if (!ogg) output.outputStream().buffered().use { out ->
                out.write(WavWriter.header(files.sumOf { it.length() }))
                for (file in files) file.inputStream().use { it.copyTo(out) }
            }
            synchronized(lock) {
                val entries = read(ctx)
                val index = entries.indexOfFirst { it.time == time && it.audio == null }
                if (index < 0 || !alwaysSaveAudio(ctx)) return
                val dir = audioDir(ctx).apply { mkdirs() }
                val target = File(dir, if (ogg) "$time.ogg" else "$time.wav")
                check(output.renameTo(target))
                try {
                    entries[index] = entries[index].copy(audio = target.name)
                    write(ctx, entries)
                } catch (e: Exception) {
                    target.delete()
                    throw e
                }
            }
            audioReady.postValue(time)
        } finally {
            temp?.delete()
            files.forEach { it.delete() }
        }
    }

    /**
     * A recording with its audio: [text] typed, or empty with [error] when it couldn't be typed.
     * [time] is the entry's time, chosen by the caller so [update] can find it. Call off the main thread,
     * and from the same thread as a later [update] of it.
     */
    fun addWithAudio(ctx: Context, time: Long, pcm: ByteArray, text: String, model: String, error: String? = null) {
        val audio = saveAudio(ctx, time, pcm)
        addEntry(ctx, Entry(time, text, model, audio, error))
    }

    /** A dictation with its sound, at its own [Recording.time]. False when the sound couldn't be saved with it. */
    fun addWithAudio(ctx: Context, rec: Recording, text: String, model: String, error: String? = null): Boolean {
        val audio = rec.wholeFile()?.let { saveAudio(ctx, rec.time, it) } ?: saveAudio(ctx, rec.time, rec.pcm())
        addEntry(ctx, Entry(rec.time, text, model, audio, error))
        return audio != null
    }

    /**
     * A recording cut off in an earlier run of the app ([Recording.recover]), dated now so it is kept as long as any
     * other. False, with nothing added, when its sound couldn't be saved.
     */
    internal fun addRecovered(ctx: Context, pcm: File, error: String): Boolean {
        val taken = synchronized(lock) { read(ctx).map { it.time }.toSet() }
        var time = System.currentTimeMillis()
        while (time in taken) time++
        val audio = saveAudio(ctx, time, pcm) ?: return false
        try { addEntry(ctx, Entry(time, "", "", audio, error)) }
        catch (e: Exception) { File(audioDir(ctx), audio).delete(); throw e }
        return true
    }

    private fun addEntry(ctx: Context, entry: Entry) = synchronized(lock) {
        val entries = read(ctx)
        entries.add(0, entry)
        write(ctx, pruned(ctx, entries))
    }

    /** Changes the entry saved at [time], for example when a kept recording is typed on a later try. False when it's gone. */
    fun update(ctx: Context, time: Long, change: (Entry) -> Entry): Boolean = synchronized(lock) {
        val entries = read(ctx)
        val found = entries.any { it.time == time }
        if (found) write(ctx, entries.map { if (it.time == time) change(it) else it })
        found
    }

    fun all(ctx: Context): List<Entry> = synchronized(lock) {
        val entries = try { read(ctx) } catch (e: Exception) {
            Log.w(TAG, "Couldn't read history", e)
            return@synchronized emptyList()
        }
        val kept = pruned(ctx, entries)
        // Showing History must work with the storage full too; the next change writes it.
        if (kept.size != entries.size) try { write(ctx, kept) } catch (e: Exception) { Log.w(TAG, "Couldn't save history", e) }
        kept
    }

    fun delete(ctx: Context, entry: Entry) = synchronized(lock) {
        val left = read(ctx).filterNot { it.time == entry.time }
        deleteAudio(ctx, entry)
        write(ctx, left)
    }

    fun clear(ctx: Context) = synchronized(lock) {
        file(ctx).delete()
        aside(ctx).forEach { it.delete() }
        audioDir(ctx).deleteRecursively()
        Unit
    }
}
