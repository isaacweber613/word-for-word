package com.kafkasl.phonewhisper

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class SharedHistoryTest {
    @Test fun sharedFilesProduceOnePlayableRecordingAndRespectDeletion() {
        val test = InstrumentationRegistry.getInstrumentation()
        val app = test.targetContext
        val pref = app.getSharedPreferences("phonewhisper", 0)
        val key = HistoryStore.ALWAYS_SAVE_AUDIO
        val before = pref.getBoolean(key, false)
        val decoded = File.createTempFile("decoded", ".pcm", app.cacheDir)
        val time = HistoryStore.add(app, "A long recording. ".repeat(500), "test")
        val entry = HistoryStore.all(app).first { it.time == time }
        fun source() = File.createTempFile("shared", ".pcm", app.cacheDir).apply {
            test.context.assets.open("speech15s.pcm").use { input -> outputStream().use { input.copyTo(it) } }
        }
        try {
            pref.edit().putBoolean(key, false).commit()
            HistoryStore.attachSharedAudio(app, time, listOf(source()))
            assertNull(HistoryStore.all(app).first { it.time == time }.audio)
            pref.edit().putBoolean(key, true).commit()
            val files = listOf(source(), source())
            val size = files.sumOf { it.length() }
            HistoryStore.attachSharedAudio(app, time, files)
            assertTrue(files.none { it.exists() })
            val saved = HistoryStore.all(app).first { it.time == time }
            val audio = HistoryStore.audioFile(app, saved)!!
            AudioDecoder.decode(app, Uri.fromFile(audio), decoded)
            assertTrue("decoded ${decoded.length()} of $size", kotlin.math.abs(decoded.length() - size) < 3200)
            HistoryStore.delete(app, saved)
            assertFalse(audio.exists())
            HistoryStore.attachSharedAudio(app, time, listOf(source()))
            assertFalse(HistoryStore.all(app).any { it.time == time })
            assertFalse(audio.exists())
        } finally {
            decoded.delete()
            HistoryStore.all(app).find { it.time == entry.time }?.let { HistoryStore.delete(app, it) }
            pref.edit().putBoolean(key, before).commit()
        }
    }
}
