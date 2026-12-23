package com.kafkasl.phonewhisper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class WavWriterTest {

    @Test fun `empty pcm produces a 44-byte RIFF WAVE header`() {
        val wav = WavWriter.encode(ByteArray(0))
        assertEquals(44, wav.size)
        assertEquals("RIFF", String(wav.copyOfRange(0, 4)))
        assertEquals("WAVE", String(wav.copyOfRange(8, 12)))
        assertEquals(36, readInt(wav, 4))
        assertEquals(16000, readInt(wav, 24))
        assertEquals(32000, readInt(wav, 28)) // 16000 Hz * 1 channel * 2 bytes
        assertEquals(0, readInt(wav, 40))
    }

    @Test fun `file size, data size and pcm bytes match the input`() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val wav = WavWriter.encode(pcm)
        assertEquals(48, wav.size)
        assertEquals(36 + pcm.size, readInt(wav, 4))
        assertEquals(pcm.size, readInt(wav, 40))
        assertArrayEquals(pcm, wav.copyOfRange(44, 48))
    }

    private fun readInt(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or
        ((buf[off + 1].toInt() and 0xFF) shl 8) or
        ((buf[off + 2].toInt() and 0xFF) shl 16) or
        ((buf[off + 3].toInt() and 0xFF) shl 24)
}
