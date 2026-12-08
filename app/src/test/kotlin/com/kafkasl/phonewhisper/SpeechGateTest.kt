package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** What ElevenLabs Live streams: speech goes out as it's spoken, silence never does. */
class SpeechGateTest {
    private fun ms(n: Int) = n / PauseSplitter.FRAME_MS

    /** Frames hold their own number; returns, per frame fed, the frame numbers let through (-1 is a pause mark). */
    private fun run(frames: Int, speech: (Int) -> Boolean): List<List<Int>> {
        val gate = SpeechGate { s -> if (speech(Math.round(s[0] * 32768f))) 0.9f else 0.05f }
        val out = ArrayList<List<Int>>()
        fun read(events: List<SpeechGate.Event>) = events.map { e ->
            when (e) {
                is SpeechGate.Audio -> (e.pcm[0].toInt() and 0xFF) or (e.pcm[1].toInt() shl 8)
                SpeechGate.Commit -> -1
            }
        }
        for (i in 0 until frames) {
            val f = ByteArray(PauseSplitter.FRAME_BYTES)
            for (s in 0 until PauseSplitter.FRAME_SAMPLES) { f[s * 2] = (i and 0xFF).toByte(); f[s * 2 + 1] = (i shr 8).toByte() }
            out.add(read(gate.feed(f, f.size)))
        }
        out.add(read(gate.finish()))
        return out
    }

    @Test
    fun speechStreamsAsItIsSpoken() {
        // 1 s of silence, then 3 s of speech.
        val start = ms(1000); val end = start + ms(3000)
        val out = run(end) { it >= start }
        // Once a quarter second of speech is heard, each speech frame goes out the moment it's fed.
        val minFrames = (PauseSplitter.MIN_SPEECH_MS + PauseSplitter.FRAME_MS - 1) / PauseSplitter.FRAME_MS
        for (i in start + minFrames until end) assertTrue("frame $i", i in out[i])
        // The silence before it isn't sent, apart from the pad.
        val sent = out.flatten().filter { it >= 0 }
        assertEquals(ms(1000) - ms(PauseSplitter.PAD_MS) - 1, sent.first())
        assertEquals(-1, out.last().last())
    }

    @Test
    fun shortGapIsSentWholeAndThinkingPauseIsNot() {
        // Speech, a 0.45 s gap (past the pad, short of a pause), speech, a 3 s pause, speech.
        val a = ms(1000); val gap1 = ms(450); val b = ms(1000); val gap2 = ms(3000); val c = ms(1000)
        val total = a + gap1 + b + gap2 + c
        val out = run(total) { it < a || it in a + gap1 until a + gap1 + b || it >= a + gap1 + b + gap2 }
        val sent = out.flatten()
        // The short gap goes out in full, in order, and doesn't end the stretch.
        assertTrue(sent.containsAll((a until a + gap1).toList()))
        assertEquals(sent.filter { it >= 0 }.sorted(), sent.filter { it >= 0 })
        // One mark at the thinking pause, one at the end.
        assertEquals(2, sent.count { it == -1 })
        val pauseSent = sent.count { it in a + gap1 + b until a + gap1 + b + gap2 }
        assertTrue("pause frames sent: $pauseSent", pauseSent <= 2 * ms(PauseSplitter.PAD_MS) + 2)
    }

    @Test
    fun silenceAndClicksAreNeverSent() {
        val out = run(ms(5000)) { it == ms(2000) || it == ms(2000) + 1 }
        assertTrue(out.flatten().isEmpty())
    }

    @Test
    fun trimmingAWholeRecordingKeepsQuietSyllables() {
        // Review 2026-12-07: trimming a whole recording must not cut a quiet syllable. A 700 ms gap between two
        // words is under the trim pause (1 s), so it goes out whole; only the 3 s pause is cut, with its 800 ms margin.
        val a = ms(1000); val gap1 = ms(700); val b = ms(1000); val gap2 = ms(3000); val c = ms(1000)
        val total = a + gap1 + b + gap2 + c
        fun math(s: FloatArray) = (Math.round(s[0] * 32768f)).let { it < a || it in a + gap1 until a + gap1 + b || it >= a + gap1 + b + gap2 }
        val gate = SpeechGate(minSpeechFrames = 1, pauseFrames = SpeechGate.TRIM_PAUSE_FRAMES,
            padFrames = SpeechGate.TRIM_PAD_FRAMES) { s -> if (math(s)) 0.9f else 0.05f }
        val sent = ArrayList<Int>()
        for (i in 0 until total) {
            val f = ByteArray(PauseSplitter.FRAME_BYTES)
            for (s in 0 until PauseSplitter.FRAME_SAMPLES) { f[s * 2] = (i and 0xFF).toByte(); f[s * 2 + 1] = (i shr 8).toByte() }
            for (e in gate.feed(f, f.size)) if (e is SpeechGate.Audio) sent.add((e.pcm[0].toInt() and 0xFF) or (e.pcm[1].toInt() shl 8))
        }
        for (e in gate.finish()) if (e is SpeechGate.Audio) sent.add((e.pcm[0].toInt() and 0xFF) or (e.pcm[1].toInt() shl 8))
        // Every frame of the short gap between the words is sent, in order.
        assertTrue(sent.containsAll((a until a + gap1).toList()))
        assertEquals(sent.sorted(), sent)
        // The long pause keeps its generous margin on each side, and the rest is dropped.
        val pauseSent = sent.count { it in a + gap1 + b until a + gap1 + b + gap2 }
        assertTrue("pause frames sent: $pauseSent", pauseSent <= 2 * ms(SpeechGate.TRIM_PAD_MS) + 2)
        assertTrue("pause frames sent: $pauseSent", pauseSent >= 2 * ms(SpeechGate.TRIM_PAD_MS) - 2)
    }
}
