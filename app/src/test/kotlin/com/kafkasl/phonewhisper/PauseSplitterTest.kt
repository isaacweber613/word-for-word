package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PauseSplitterTest {
    private val frameMs = PauseSplitter.FRAME_MS

    /**
     * Feeds frames whose samples all hold their own frame number, so each piece shows which frames
     * it got. [speech] says which frame numbers are speech.
     */
    private fun run(frames: Int, speech: (Int) -> Boolean): Pair<List<List<Int>>, List<Int>?> {
        val splitter = PauseSplitter { s -> if (speech(Math.round(s[0] * 32768f))) 0.9f else 0.05f }
        val pieces = ArrayList<List<Int>>()
        for (i in 0 until frames) {
            val f = ByteArray(PauseSplitter.FRAME_BYTES)
            for (s in 0 until PauseSplitter.FRAME_SAMPLES) { f[s * 2] = (i and 0xFF).toByte(); f[s * 2 + 1] = (i shr 8).toByte() }
            splitter.feed(f, f.size).forEach { pieces.add(numbers(it)) }
        }
        return pieces to splitter.finish()?.let { numbers(it) }
    }

    private fun numbers(piece: ByteArray) = (0 until piece.size / PauseSplitter.FRAME_BYTES).map { k ->
        val o = k * PauseSplitter.FRAME_BYTES
        (piece[o].toInt() and 0xFF) or (piece[o + 1].toInt() shl 8)
    }

    private fun ms(n: Int) = n / frameMs

    @Test
    fun thinkingPauseIsCutAndNotSent() {
        // 2 s of speech, a 3 s pause, 2 s of speech.
        val a = ms(2000); val gap = ms(3000); val b = ms(2000)
        val (pieces, last) = run(a + gap + b) { it < a || it >= a + gap }
        assertEquals(1, pieces.size)
        val sent = pieces[0] + last!!
        // Each frame at most once, in order.
        assertEquals(sent.sorted(), sent)
        assertEquals(sent.toSet().size, sent.size)
        // All speech is sent; most of the pause isn't.
        assertTrue(sent.containsAll((0 until a) + (a + gap until a + gap + b)))
        val pauseSent = sent.count { it in a until a + gap }
        assertTrue("pause frames sent: $pauseSent of $gap", pauseSent * frameMs <= 2 * PauseSplitter.PAD_MS + frameMs)
    }

    @Test
    fun shortBreathDoesNotCut() {
        val a = ms(1500); val gap = ms(300)
        val (pieces, last) = run(a + gap + a) { it < a || it >= a + gap }
        assertTrue(pieces.isEmpty())
        assertEquals((0 until a + gap + a).toList(), last)
    }

    @Test
    fun silenceAloneIsNeverSent() {
        val (pieces, last) = run(ms(5000)) { false }
        assertTrue(pieces.isEmpty())
        assertNull(last)
    }

    @Test
    fun aClickAloneIsNotSent() {
        // 100 ms of "speech" in 3 s of quiet: shorter than the 250 ms minimum.
        val (pieces, last) = run(ms(3000)) { it in 40 until 43 }
        assertTrue(pieces.isEmpty())
        assertNull(last)
    }

    @Test
    fun leadingSilenceIsDroppedButWordStartsKept() {
        val quiet = ms(4000)
        val (_, last) = run(quiet + ms(1000)) { it >= quiet }
        assertEquals(quiet - ms(PauseSplitter.PAD_MS) - 1, last!!.first() - 0)
    }

    @Test
    fun pieceCarriesOnAnUnfinishedSentence() {
        // Isaac's take: "...I think it's fine because" then, after a pause, "Till it captures..."
        assertEquals("till it captures", PauseSplitter.carryOn("I think it's fine because", "Till it captures"))
        assertEquals("Then I left.", PauseSplitter.carryOn("I went home.", "Then I left."))
        assertEquals("What now?", PauseSplitter.carryOn("Really?\"", "What now?"))
        assertEquals("I'm here", PauseSplitter.carryOn("and then", "I'm here"))
        assertEquals("I think so", PauseSplitter.carryOn("and then", "I think so"))
        assertEquals("OK fine", PauseSplitter.carryOn("and then", "OK fine"))
        assertEquals("First piece", PauseSplitter.carryOn(null, "First piece"))
        assertEquals(" so", PauseSplitter.carryOn("yes", " So"))
    }
}
