package com.kafkasl.phonewhisper

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Speaker labels on shared files (Speakers, 2026-12-16): turns, joining pieces, names, and the text History keeps. */
class SpeakersTest {
    private fun v(vararg x: Float) = x
    private fun job(words: List<Pair<String, Int?>>, prints: List<FloatArray>) = JSONObject()
        .put("text", words.joinToString(" ") { it.first })
        .put("words", JSONArray(words.map { (w, k) -> JSONObject().put("w", w).apply { if (k != null) put("spk", k) } }))
        .put("speakers", JSONObject().put("count", prints.size).put("prints", JSONArray(prints.map { p -> JSONArray(p.map { it.toDouble() }) })))

    @Test fun wordsBecomeTurns() {
        val p = Speakers.parse(job(listOf("a" to 0, "b" to 0, "c" to 1, "d" to 0), listOf(v(1f, 0f), v(0f, 1f))))!!
        assertEquals(listOf(0 to "a b", 1 to "c", 0 to "d"), p.turns)
    }

    @Test fun oneVoiceHasNoSpeakerOnItsWords() {
        val p = Speakers.parse(job(listOf("a" to null, "b" to null), listOf(v(1f, 0f))))!!
        assertEquals(listOf(0 to "a b"), p.turns)
    }

    @Test fun noSpeakersInTheAnswer() {
        assertNull(Speakers.parse(JSONObject().put("text", "a b")))
        assertNull(Speakers.parse(null))
    }

    @Test fun piecesOfOneFileKeepOnePersonOneNumber() {
        val share = Speakers.Share()
        // piece 2 numbers its speakers the other way round; the voices say who is who
        val a = share.add(Speakers.parse(job(listOf("x" to 0, "y" to 1), listOf(v(1f, 0f), v(0f, 1f))))!!)
        val b = share.add(Speakers.parse(job(listOf("z" to 0, "w" to 1), listOf(v(0.05f, 1f), v(1f, 0.05f))))!!)
        assertEquals(listOf(0 to "x", 1 to "y"), a)
        assertEquals(listOf(1 to "z", 0 to "w"), b)
        assertEquals(2, share.prints.size)
    }

    @Test fun aNewVoiceInALaterPieceIsANewSpeaker() {
        val share = Speakers.Share()
        share.add(Speakers.parse(job(listOf("x" to null), listOf(v(1f, 0f, 0f))))!!)
        val b = share.add(Speakers.parse(job(listOf("y" to null), listOf(v(0f, 0f, 1f))))!!)
        assertEquals(listOf(1 to "y"), b)
    }

    @Test fun pairingTakesTheMostAlikeFirstAndEachOnce() {
        val got = Speakers.pair(listOf(v(1f, 0f), v(0.9f, 0.1f)), listOf(v(1f, 0f)), 0.5f)
        assertEquals(listOf<Int?>(0, null), got)
        assertEquals(listOf<Int?>(null), Speakers.pair(listOf(v(0f, 1f)), listOf(v(1f, 0f)), 0.5f))
    }

    @Test fun textLabelsTwoVoicesAndUsesNames() {
        val labels = Speakers.Labels(listOf(listOf(0 to "a", 0 to "b", 1 to "c"), listOf(-1 to "d", 1 to "e")),
            listOf(v(1f, 0f), v(0f, 1f)), listOf(null, "Moshe"))
        assertEquals("Speaker 1: a b\nMoshe: c\n\nd\nMoshe: e", labels.text())
        assertEquals("Rivka: a b\nMoshe: c\n\nd\nMoshe: e", labels.withNames(listOf("Rivka", "Moshe")).text())
        val back = Speakers.Labels.fromJson(labels.toJson())!!
        assertEquals(labels.text(), back.text())
    }

    @Test fun oneUnnamedVoiceIsPlainText() {
        val labels = Speakers.Labels(listOf(listOf(0 to "a", 0 to "b")), listOf(v(1f, 0f)), listOf(null))
        assertEquals("a b", labels.text())
        assertEquals("Moshe: a b", labels.withNames(listOf("Moshe")).text())
    }
}
