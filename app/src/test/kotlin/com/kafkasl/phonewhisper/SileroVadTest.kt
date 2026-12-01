package com.kafkasl.phonewhisper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SileroVadTest {
    /** The Kotlin model gives onnxruntime's answers (silero-expected.txt) on the first 6 s of the app's speech test clip. */
    @Test
    fun matchesOnnxRuntime() {
        val vad = SileroVad(SileroVad.Weights(File("../models/silero-vad-v6.bin").readBytes()))
        val pcm = File("src/androidTest/assets/speech15s.pcm").readBytes()
        val shorts = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val expected = javaClass.classLoader!!.getResource("silero-expected.txt")!!.readText().trim().lines().map { it.toFloat() }
        val frame = FloatArray(SileroVad.FRAME)
        var worst = 0f
        var speech = 0
        val started = System.nanoTime()
        for (want in expected) {
            for (i in frame.indices) frame[i] = shorts.get() / 32768f
            val got = vad.probability(frame)
            worst = maxOf(worst, kotlin.math.abs(got - want))
            if (got > 0.5f) speech++
        }
        val msPerFrame = (System.nanoTime() - started) / 1e6 / expected.size
        println("Silero: ${expected.size} frames, worst difference $worst, $speech speech frames, ${"%.2f".format(msPerFrame)} ms a frame")
        assertTrue("worst difference $worst", worst < 1e-4f)
        assertEquals(143, speech)
    }
}
