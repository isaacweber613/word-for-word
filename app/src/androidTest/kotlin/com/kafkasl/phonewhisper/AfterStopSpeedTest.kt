package com.kafkasl.phonewhisper

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Base64
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import okio.buffer
import okio.source
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

/**
 * How long the text waits on the phone after the person stops recording (Isaac, 2026-11-20:
 * "can you make a test, some better if it's like automatic test that would block any regressions
 * in this speed?"). 0.9.7 and 0.9.8 compressed the whole recording after the stop, about 7 s
 * after 12.5 s of speech on his Pixel; 0.9.9 compresses while recording and takes 14 to 24 ms.
 * Isaac: under 50 ms after the stop is fine.
 *
 * A 15 s speech clip (Windows text to speech, assets/speech15s.pcm, 16 kHz 16-bit mono) is fed in
 * the microphone's own piece size at real-time pace, the way WhisperAccessibilityService records.
 */
@RunWith(AndroidJUnit4::class)
class AfterStopSpeedTest {
    companion object {
        private const val TAG = "AfterStopSpeed"
        private const val LIMIT_MS = 50.0
        private const val SECONDS = 15

        private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
        private lateinit var clip: ByteArray
        private lateinit var server: FakeServer
        private var coldMs = 0.0

        /**
         * Runs one dictation first, so starting the codec, OkHttp and the JSON code for the first
         * time in this process isn't counted. Reports those cold times.
         */
        @BeforeClass @JvmStatic fun warmUp() {
            clip = InstrumentationRegistry.getInstrumentation().context.assets.open("speech15s.pcm").use { it.readBytes() }
            assertEquals(SECONDS * 32000, clip.size)
            server = FakeServer()
            TranscriberClient.serverUrl = server.url
            TranscriberClient.openRouterUrl = server.url
            // The Play build with no key uses the free-minutes server; the GitHub builds need a key.
            context.getSharedPreferences("phonewhisper", Context.MODE_PRIVATE).edit().apply {
                remove("cloud_model"); remove("language"); remove("verbatim")
                if (FreeMinutes.available) remove("api_key") else putString("api_key", "test-key")
                // A phone Google Play already vouched for, as every phone is after its first recording.
                putString("device_token", "0".repeat(64))
            }.commit()

            // The whole recording in one request with a length, as this server reads it; uploading
            // while recording and trimming pauses are timed by the latency bench (bench/README.md).
            CloudTranscription.uploadWhileRecording = false
            TranscriberClient.serverTakesOgg = false
            CloudTranscription.trimPauses = false
            CloudTranscription.warm(context)
            val take = CloudTranscription.begin(context)
            val pcm = record(take::write)
            coldMs = ms { take.stream!!.finish() }
            // finish() again returns the same file at once, so this times only the rest of the path.
            val restMs = dictate(take, pcm)
            report("Cold (first time in this process): compression %.1f ms, then %.1f ms more to upload start".format(coldMs, restMs))
        }

        @AfterClass @JvmStatic fun stopServer() {
            server.close()
            CloudTranscription.uploadWhileRecording = true
            TranscriberClient.serverTakesOgg = true
            CloudTranscription.trimPauses = true
            TranscriberClient.serverUrl = BuildConfig.SERVICE_URL + "/v1/transcriptions"
            TranscriberClient.openRouterUrl = "https://openrouter.ai/api/v1/audio/transcriptions"
        }

        /**
         * The stop, as stopAndTranscribe and transcribeApi run it:
         * CloudTranscription.send with the take. Returns ms from the stop to the upload's first
         * byte reaching [server], and checks the upload and the answer.
         */
        fun dictate(take: CloudTranscription.Take, pcm: ByteArray): Double {
            val done = CountDownLatch(1)
            var outcome: CloudTranscription.Outcome? = null
            val stoppedAt = System.nanoTime()
            take.stoppedNs = stoppedAt
            if (CloudTranscription.uploadWhileRecording) take.finishUpload()
            CloudTranscription.send(context, pcm, take) { outcome = it; done.countDown() }
            assertTrue("no answer", done.await(30, TimeUnit.SECONDS))
            assertEquals("Hi Sarah.", outcome?.text)
            val raw = CloudTranscription.uploadWhileRecording && FreeMinutes.available
            assertEquals(raw, server.raw)
            val ogg = if (raw) server.postBody!! else {
                val audio = JSONObject(String(server.postBody!!)).getJSONObject("input_audio")
                assertEquals("ogg", audio.getString("format"))
                Base64.decode(audio.getString("data"), Base64.DEFAULT)
            }
            assertValidOggOpus(ogg)
            report("Body fully received %.1f ms after the stop".format((server.postReceived - stoppedAt) / 1e6))
            if (CloudTranscription.uploadWhileRecording) {
                assertTrue("audio must arrive during speech", server.postStarted < stoppedAt)
                report("Streaming stop to last byte %.1f ms".format((server.postReceived - stoppedAt) / 1e6))
            }
            return (server.postStarted - stoppedAt) / 1e6
        }

        /**
         * Plays the clip into [stream] as the microphone would: pieces of AudioRecord's minimum
         * buffer, each handed over when it would have finished recording. Returns the PCM.
         */
        fun record(write: (ByteArray, Int) -> Unit): ByteArray {
            val piece = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val start = System.nanoTime()
            var at = 0
            while (at < clip.size) {
                val n = minOf(piece, clip.size - at)
                val due = start + (at + n) * 1_000_000_000L / 32000
                while (System.nanoTime() < due) LockSupport.parkNanos(due - System.nanoTime())
                write(clip.copyOfRange(at, at + n), n)
                at += n
            }
            return clip
        }

        inline fun ms(block: () -> Unit): Double {
            val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1e6
        }

        /** Shows in the Gradle test output (instrumentation status) and in logcat. */
        fun report(line: String) {
            Log.i(TAG, line)
            InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply { putString("stream", "$line\n") })
        }

        /** Checks the Ogg pages (RFC 7845) and that Android's own reader opens it as 15 s of Opus. */
        fun assertValidOggOpus(ogg: ByteArray) {
            var i = 0
            var pages = 0
            var lastFlags = 0
            var granule = 0L
            while (i < ogg.size) {
                assertEquals("OggS", String(ogg, i, 4))
                val segs = ogg[i + 26].toInt() and 0xFF
                var len = 27 + segs
                for (s in 0 until segs) len += ogg[i + 27 + s].toInt() and 0xFF
                val page = ogg.copyOfRange(i, i + len)
                val stored = (0 until 4).fold(0) { acc, b -> acc or ((page[22 + b].toInt() and 0xFF) shl (8 * b)) }
                assertEquals("checksum of page $pages", OggWriter.crc(page.copyOf().also { for (k in 22..25) it[k] = 0 }), stored)
                if (pages == 0) assertEquals("OpusHead", String(page, 27 + segs, 8))
                if (pages == 1) assertEquals("OpusTags", String(page, 27 + segs, 8))
                granule = (0 until 8).fold(0L) { acc, b -> acc or ((page[6 + b].toLong() and 0xFF) shl (8 * b)) }
                lastFlags = page[5].toInt()
                pages++
                i += len
            }
            assertEquals("last page ends the stream", 0x04, lastFlags)
            assertTrue("audio pages after head and tags", pages > 2)
            // 15 s at 48 kHz, plus the encoder delay (pre-skip) and up to one 20 ms packet.
            assertTrue("granule $granule", granule in SECONDS * 48000L..SECONDS * 48000L + 960 + 48000 / 10)

            val file = File(context.cacheDir, "speed-test.ogg").apply { writeBytes(ogg) }
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(file.path)
                assertEquals(1, extractor.trackCount)
                val format = extractor.getTrackFormat(0)
                assertEquals(MediaFormat.MIMETYPE_AUDIO_OPUS, format.getString(MediaFormat.KEY_MIME))
                val us = format.getLong(MediaFormat.KEY_DURATION)
                assertTrue("duration $us us", us in (SECONDS * 1_000_000L - 100_000)..(SECONDS * 1_000_000L + 100_000))
            } finally {
                extractor.release(); file.delete()
            }
        }
    }

    /** OggOpus.Stream, exactly as the recorder uses it: only finish() runs after the stop. */
    @Test fun compressingAfterTheStopTakesUnder50ms() {
        val stream = OggOpus.Stream.start()!!
        val pcm = record(stream::write)
        var ogg: ByteArray? = null
        val warmMs = ms { ogg = stream.finish() }
        report("Warm after-stop compression: %.1f ms (cold %.1f ms), %d bytes Ogg from %d bytes WAV"
            .format(warmMs, coldMs, ogg?.size ?: 0, pcm.size + 44))

        assertNotNull("compressing failed", ogg)
        assertValidOggOpus(ogg!!)
        // 24 kbit/s Opus is about a tenth of 256 kbit/s WAV; a fifth leaves room and still catches no compression.
        assertTrue("Ogg ${ogg!!.size} bytes isn't much smaller than WAV ${pcm.size + 44}", ogg!!.size < (pcm.size + 44) / 5)
        assertTrue("after-stop compression took %.1f ms, limit %.0f ms".format(warmMs, LIMIT_MS), warmMs < LIMIT_MS)
    }

    /**
     * The dictation path after the stop, as WhisperAccessibilityService.transcribeApi runs it:
     * CloudTranscription.send with the take, the request body, and OkHttp starting the
     * upload to a server on the phone ([FakeServer]). Timed to the request's first byte reaching
     * the server: everything before it is the phone's work; the body's trip after it is the
     * network's. Catches any change that compresses the whole recording after the stop again,
     * such as CloudTranscription ignoring the stream.
     */
    @Test fun stopToUploadStartTakesUnder50ms() {
        // Recording starts: compress while recording and open the connection (startRecording).
        CloudTranscription.warm(context)
        val take = CloudTranscription.begin(context)
        val pcm = record(take::write)
        val stopToSentMs = dictate(take, pcm)
        report("Warm stop to upload started: %.1f ms".format(stopToSentMs))
        assertTrue("stop to upload started took %.1f ms, limit %.0f ms".format(stopToSentMs, LIMIT_MS), stopToSentMs < LIMIT_MS)
    }

    @Test fun shortRecordingArrivesIntactWithItsFinalPage() {
        CloudTranscription.uploadWhileRecording = true
        TranscriberClient.serverTakesOgg = true
        try {
            val pcm = clip.copyOf(16000) // half a second
            val take = CloudTranscription.begin(context)
            take.write(pcm, pcm.size)
            val ogg = take.finishUpload()!!
            val done = CountDownLatch(1)
            CloudTranscription.send(context, pcm, take) { if (it.text == "Hi Sarah.") done.countDown() }
            assertTrue(done.await(30, TimeUnit.SECONDS))
            val received = if (server.raw) server.postBody!! else Base64.decode(
                JSONObject(String(server.postBody!!)).getJSONObject("input_audio").getString("data"), Base64.DEFAULT)
            assertTrue(ogg.contentEquals(received))
        } finally {
            CloudTranscription.uploadWhileRecording = false
            TranscriberClient.serverTakesOgg = false
        }
    }

    @Test fun stalledStreamRetriesIntactWithTheSameRecordingId() {
        org.junit.Assume.assumeTrue(FreeMinutes.available)
        CloudTranscription.uploadWhileRecording = true
        TranscriberClient.serverTakesOgg = true
        server.stallNext = true
        try {
            val pcm = clip.copyOf(32000)
            val take = CloudTranscription.begin(context)
            take.write(pcm, pcm.size)
            val ogg = take.finishUpload()!!
            val done = CountDownLatch(1)
            var answer: String? = null
            val start = System.nanoTime()
            CloudTranscription.send(context, pcm, take) { answer = it.text; done.countDown() }
            assertTrue("stalled upload did not recover", done.await(30, TimeUnit.SECONDS))
            report("Stalled stream to recovered text: %.1f ms".format((System.nanoTime() - start) / 1e6))
            assertEquals("Hi Sarah.", answer)
            assertNotNull(server.stalledId)
            assertEquals(take.target.recordingId, server.stalledId)
            assertEquals(server.stalledId, server.lastId)
            assertTrue(ogg.contentEquals(server.stalledBody))
            assertTrue(ogg.contentEquals(server.postBody))
        } finally {
            server.stallNext = false
            CloudTranscription.uploadWhileRecording = false
            TranscriberClient.serverTakesOgg = false
        }
    }

    @Test fun streamingSendsDuringSpeechAndPreservesTheCompleteRecording() {
        CloudTranscription.uploadWhileRecording = true
        TranscriberClient.serverTakesOgg = true
        try {
            val take = CloudTranscription.begin(context)
            dictate(take, record(take::write))
        } finally {
            CloudTranscription.uploadWhileRecording = false
            TranscriberClient.serverTakesOgg = false
        }
    }

    /**
     * A tiny HTTP server on the phone that notes when a POST's first byte arrives. Answers HEAD
     * (CloudTranscription.warm) with 404 and a POST with a transcript, on a kept-alive connection.
     */
    private class FakeServer : AutoCloseable {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${socket.localPort}/v1/transcriptions"
        @Volatile var postStarted = 0L
        @Volatile var postReceived = 0L
        @Volatile var postBody: ByteArray? = null
        @Volatile var raw = false
        @Volatile var stallNext = false
        @Volatile var stalledBody: ByteArray? = null
        @Volatile var stalledId: String? = null
        @Volatile var lastId: String? = null

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = try { socket.accept() } catch (_: Exception) { break }
                    thread(isDaemon = true) { client.use { serve(it) } }
                }
            }
        }

        private fun serve(client: Socket) {
            val input = client.source().buffer()
            val output = client.getOutputStream()
            while (!input.exhausted()) {
                val arrived = System.nanoTime()
                val post = input.readUtf8LineStrict().startsWith("POST")
                val headers = generateSequence { input.readUtf8LineStrict().takeIf { it.isNotEmpty() } }
                    .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                val reply = if (post) {
                    postStarted = arrived
                    raw = headers["content-type"] == "audio/ogg"
                    postBody = headers["content-length"]?.let { input.readByteArray(it.toLong()) } ?: okio.Buffer().apply {
                        while (true) {
                            val n = input.readUtf8LineStrict().toLong(16)
                            write(input.readByteArray(n))
                            input.readUtf8LineStrict()
                            if (n == 0L) break
                        }
                    }.readByteArray()
                    postReceived = System.nanoTime()
                    lastId = headers["x-recording-id"]
                    if (stallNext) {
                        stallNext = false
                        stalledId = lastId
                        stalledBody = postBody
                        // Never send headers. Wait for OkHttp to time out and close this socket.
                        input.exhausted()
                        return
                    }
                    val json = """{"text":"Hi Sarah."}"""
                    "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${json.length}\r\n\r\n$json"
                } else "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n"
                output.write(reply.toByteArray()); output.flush()
            }
        }

        override fun close() = socket.close()
    }
}

