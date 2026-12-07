package com.kafkasl.phonewhisper

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport

/**
 * The latency bench (bench/README.md): plays each test clip into the dictation path at the
 * microphone's pace, "releases the button", and times release to text against bench/fake-server.mjs
 * (reached through `adb reverse`). Skipped unless bench/run.sh passes `-e bench <label>`, so the
 * release script's emulator run doesn't need the fake server.
 *
 * Each run adds one JSON line to files/bench/results.jsonl (the app's own storage), which bench/run.sh pulls.
 */
@RunWith(AndroidJUnit4::class)
class InstantTextBench {
    private val args = InstrumentationRegistry.getArguments()
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val main = Handler(Looper.getMainLooper())

    @Test fun releaseToText() {
        val label = args.getString("bench")
        assumeTrue("run through bench/run.sh", label != null)
        val server = args.getString("server") ?: "http://127.0.0.1:8799"
        val plan = (args.getString("clips") ?: "clip10s:3").split(",").map { it.split(":").let { p -> p[0] to p[1].toInt() } }
        TranscriberClient.serverUrl = "$server/v1/transcriptions"
        TranscriberClient.openRouterUrl = "$server/v1/transcriptions"
        // The Play build with no key: Word for Word's server, as most people use it.
        context.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE).edit().apply {
            remove("cloud_model"); remove("language"); remove("verbatim"); remove("api_key")
        }.commit()
        val dir = File(context.filesDir, "bench")
        val results = File(dir, "results.jsonl")
        for ((clip, reps) in plan) {
            val pcm = File(dir, "$clip.pcm").readBytes()
            control("$server/bench/clip?name=$clip&label=$label")
            repeat(reps) { rep ->
                val r = dictate(pcm)
                val last = JSONObject(URL("$server/bench/last").readText())
                val line = JSONObject().put("label", label).put("clip", clip).put("rep", rep)
                    .put("clipSeconds", pcm.size / 32000.0)
                    .put("releaseToTextMs", r.first).put("text", r.second != null)
                    .put("server", last)
                results.appendText("$line\n")
                report("$label $clip #$rep: release to text %.0f ms, %d bytes on the wire, %.2f s of audio"
                    .format(r.first, last.optLong("wireBytes"), last.optDouble("audioSeconds")))
                assertTrue("no text for $clip", r.second != null)
            }
        }
    }

    /**
     * One dictation as WhisperAccessibilityService runs it: startRecording, the microphone thread,
     * then stopAndTranscribe and transcribeApi on the main thread. Returns ms from the release to
     * the text being ready to type (on the main thread), and the text.
     */
    private fun dictate(clip: ByteArray): Pair<Double, String?> {
        val piece = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        // startRecording
        val out = ByteArrayOutputStream()
        val opus = OggOpus.Stream.start()
        CloudTranscription.warm(context)
        // The microphone thread, at the microphone's pace.
        val start = System.nanoTime()
        var at = 0
        while (at < clip.size) {
            val n = minOf(piece, clip.size - at)
            val due = start + (at + n) * 1_000_000_000L / 32000
            while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime())
            val buf = clip.copyOfRange(at, at + n)
            out.write(buf, 0, n)
            opus?.write(buf, n)
            at += n
        }
        // The release: stopAndTranscribe on the main thread.
        val done = CountDownLatch(1)
        var released = 0L
        var typedAt = 0L
        var text: String? = null
        main.post {
            released = System.nanoTime()
            val pcm = out.toByteArray()
            CloudTranscription.run(context, WavWriter.encode(pcm), opus) { o ->
                main.post { text = o.text; typedAt = System.nanoTime(); done.countDown() }
            }
        }
        assertTrue("no answer", done.await(120, TimeUnit.SECONDS))
        return (typedAt - released) / 1e6 to text
    }

    private fun control(url: String) {
        (URL(url).openConnection() as HttpURLConnection).run {
            requestMethod = "POST"; doOutput = true; outputStream.close(); inputStream.readBytes(); disconnect()
        }
    }

    private fun report(line: String) {
        Log.i("InstantTextBench", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "$line\n") })
    }
}
