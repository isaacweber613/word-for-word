package com.kafkasl.phonewhisper

import android.content.Context
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * The sound of one dictation (16 kHz, 16-bit mono), written to a private file as the microphone gives it (review
 * 2026-12-23: it was only in memory until the words came back, so the app being closed, updated or running out of
 * memory lost everything said). The file goes once the words are in History, or when the person throws the
 * recording away. A file still there when the app starts belongs to a recording that was cut off: [recover] puts
 * it in History, where it can be played, saved and shared.
 *
 * When the phone's storage is full, what doesn't fit in the file stays in memory, so the dictation still works.
 */
class Recording internal constructor(private val dir: File, val time: Long = System.currentTimeMillis()) {
    /** The app's name for this recording on every try at it, a tap on Try again too, so the server counts it once. */
    val id: String = UUID.randomUUID().toString()
    /** The compressed file the first try sent and its seconds of sound: a later try sends the same one. */
    @Volatile internal var sent: Pair<ByteArray, Double>? = null
    /** History already has an entry for this recording, at [time]. Only read and written where History is written. */
    internal var inHistory = false

    private var file = File(dir, "$time$OPEN")
    private var out: FileOutputStream? = try { dir.mkdirs(); FileOutputStream(file) } catch (e: Exception) { noFile(e); null }
    private var inFile = 0L
    private val rest = ByteArrayOutputStream()

    private fun noFile(e: Exception) { Log.w(TAG, "Couldn't write the recording's file; keeping the rest in memory", e) }

    val size: Long @Synchronized get() = inFile + rest.size()

    @Synchronized
    fun write(pcm: ByteArray, n: Int) {
        val o = out
        if (o != null) try {
            o.write(pcm, 0, n)
            inFile += n
            return
        } catch (e: Exception) {
            noFile(e)
            close()
        }
        rest.write(pcm, 0, n)
    }

    /** No more sound comes. */
    @Synchronized
    fun close() {
        try { out?.close() } catch (_: Exception) {}
        out = null
    }

    /** All of the sound. Large for a long recording (1.9 MB a minute), so only where it is needed whole. */
    @Synchronized
    fun pcm(): ByteArray {
        // A write the storage refused may have left a part behind; only [inFile] bytes of the file count.
        val all = ByteArray((inFile + rest.size()).toInt())
        if (inFile > 0) java.io.DataInputStream(file.inputStream()).use { it.readFully(all, 0, inFile.toInt()) }
        rest.toByteArray().copyInto(all, inFile.toInt())
        return all
    }

    /** The file holding all of the sound, or null when some of it is only in memory. */
    @Synchronized
    internal fun wholeFile(): File? = file.takeIf { rest.size() == 0 && it.length() == inFile }

    /** History has the sound now: the file is only for another try, and [recover] must not bring it back. */
    @Synchronized
    internal fun saved() {
        val done = File(dir, "$time$SAVED")
        if (file.renameTo(done)) file = done
    }

    /** The words are typed, or the person threw the recording away. */
    @Synchronized
    fun delete() {
        close()
        file.delete()
        rest.reset()
        inFile = 0
    }

    companion object {
        private const val TAG = "PhoneWhisper"
        private const val OPEN = ".pcm"
        private const val SAVED = ".saved"
        const val INTERRUPTED = "the recording was interrupted"
        /** A third of a second: less is a slip of the finger, not a recording. */
        const val MIN_BYTES = 32000 / 3

        private fun dir(context: Context) = File(context.filesDir, "recording")

        fun start(context: Context) = Recording(dir(context))

        /** What an earlier run of the app left behind. Call as the app starts, before anything can record. */
        fun leftover(context: Context): List<File> = dir(context).listFiles().orEmpty().sortedBy { it.name }

        /** Puts recordings that were cut off ([leftover]) in History with their sound. One that can't be saved stays for next time. */
        fun recover(context: Context, files: List<File>) {
            for (f in files) try {
                if (f.name.endsWith(SAVED) || f.length() < MIN_BYTES) { f.delete(); continue }
                if (HistoryStore.addRecovered(context, f, INTERRUPTED)) f.delete()
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't recover a recording", e)
            }
        }
    }
}
