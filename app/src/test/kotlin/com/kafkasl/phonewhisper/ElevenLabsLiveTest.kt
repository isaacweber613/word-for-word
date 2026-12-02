package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Against the real ElevenLabs service, so it runs only with a key: set ELEVENLABS_KEY_FILE to a
 * file holding one. Streams the app's speech test clip the way a recording does (Silero, then
 * SpeechGate, at the microphone's pace), with a 20 s silent pause in the middle, which tests that
 * the connection and its context survive a long pause without silence being sent.
 */
class ElevenLabsLiveTest {
    private val keyFile = System.getenv("ELEVENLABS_KEY_FILE")

    private class Recorder : ElevenLabsLive.Listener {
        val texts = ArrayList<String>()
        val failures = ArrayList<String>()
        var sentAny = false
        val done = CountDownLatch(1)
        val started = System.currentTimeMillis()
        private fun at() = "%5.1f s".format((System.currentTimeMillis() - started) / 1000.0)
        override fun onText(text: String, pcm: ByteArray) { synchronized(texts) { texts.add(text) }; println("${at()} TEXT: $text (${pcm.size / 32} ms)") }
        override fun onPartial(text: String) { println("${at()} PARTIAL: $text") }
        override fun onFailure(message: String, pcm: ByteArray, fatal: Boolean) { failures.add(message); println("FAIL ($fatal): $message") }
        override fun onDone(sentAny: Boolean) { this.sentAny = sentAny; done.countDown() }
    }

    private fun stream(key: String, pcm: ByteArray): Recorder {
        ElevenLabsLive.base64 = { java.util.Base64.getEncoder().encodeToString(it) }
        val vad = SileroVad(SileroVad.Weights(File("../models/silero-vad-v6.bin").readBytes()))
        val gate = SpeechGate(minSpeechFrames = 1) { vad.probability(it) }
        val r = Recorder()
        val live = ElevenLabsLive(key, "en", verbatim = true, listener = r)
        val chunk = 3200
        var sentBytes = 0
        var i = 0
        while (i < pcm.size) {
            val n = minOf(chunk, pcm.size - i)
            val events = gate.feed(pcm.copyOfRange(i, i + n), n)
            live.handle(events); events.forEach { if (it is SpeechGate.Audio) sentBytes += it.pcm.size }
            i += n
            Thread.sleep(100)
        }
        gate.finish().let { ev -> live.handle(ev); ev.forEach { if (it is SpeechGate.Audio) sentBytes += it.pcm.size } }
        live.finish()
        assertTrue("no answer", r.done.await(90, TimeUnit.SECONDS))
        println("Sent ${sentBytes / 32} ms of ${pcm.size / 32} ms")
        return r
    }

    @Test
    fun streamsSpeechAcrossALongPause() {
        assumeTrue(keyFile != null)
        val key = File(keyFile!!).readText().trim()
        val clip = File("src/androidTest/assets/speech15s.pcm").readBytes()
        val pcm = clip + ByteArray(20 * 32000) + clip
        val r = stream(key, pcm)
        assertTrue(r.failures.toString(), r.failures.isEmpty())
        assertTrue(r.sentAny)
        val all = r.texts.joinToString(" ")
        println("ALL: $all")
        assertTrue(all.split(" ").size > 40)
    }

    @Test
    fun badKeyFails() {
        assumeTrue(keyFile != null)
        val clip = File("src/androidTest/assets/speech15s.pcm").readBytes().copyOf(32000 * 4)
        val r = stream("sk_not_a_real_key", clip)
        assertEquals(1, r.failures.size)
        println("Bad key says: ${r.failures}")
    }
}
