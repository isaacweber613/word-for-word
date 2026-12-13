package com.kafkasl.phonewhisper

import java.io.ByteArrayOutputStream

/**
 * Wraps Opus packets in an Ogg file (RFC 7845). Android's own Ogg muxer writes files that
 * Microsoft's MAI-Transcribe 2 rejects as "malformed" (tested 2026-11-19; the same audio
 * re-wrapped by ffmpeg was accepted), so the app writes the pages itself.
 */
object OggWriter {
    private const val SERIAL = 0x57464f57 // "WFOW"
    private const val PACKETS_PER_PAGE = 10 // 200 ms, about 600 bytes at 24 kbit/s

    /** [packets] are raw Opus packets; [preSkip] is in 48 kHz samples; [inputRate] is informational. */
    fun write(packets: List<ByteArray>, preSkip: Int, inputRate: Int, channels: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        val pages = Pages(inputRate, channels) { bytes, _ -> out.write(bytes) }
        pages.preSkip = preSkip
        packets.forEach { pages.add(it) }
        pages.finish()
        return out.toByteArray()
    }

    /**
     * Writes the same file as [write] a page at a time, so it can be uploaded while it is being
     * recorded (CloudTranscription.Take). Each finished page goes to [out] as soon as the next
     * packet starts a new one; the head and tags go out with the first audio page, so a recording
     * shorter than a page sends nothing until [finish]. The last page waits for [finish], which
     * marks it as the end of the stream.
     */
    class Pages(private val inputRate: Int, private val channels: Int = 1, private val out: (ByteArray, Boolean) -> Unit) {
        /** In 48 kHz samples; set before the first page goes out. */
        var preSkip = 312
        private var seq = 0
        private var started = false
        private var granule = 0L
        private val pending = ArrayList<ByteArray>()
        private var segs = 0

        fun add(packet: ByteArray) {
            val need = packet.size / 255 + 1
            // Start short uploads early and keep the last page small.
            if (pending.size >= PACKETS_PER_PAGE || segs + need > 255) flush(last = false)
            pending.add(packet); segs += need
        }

        /** Sends what's left as the last page. */
        fun finish() = flush(last = true)

        private fun flush(last: Boolean) {
            val bytes = ByteArrayOutputStream()
            if (!started) {
                started = true
                granule = preSkip.toLong()
                val head = ByteArrayOutputStream().apply {
                    write("OpusHead".toByteArray())
                    write(1); write(channels)
                    le16(this, preSkip); le32(this, inputRate); le16(this, 0); write(0)
                }.toByteArray()
                page(bytes, listOf(head), 0L, seq++, 0x02)
                val vendor = "Word for Word".toByteArray()
                val tags = ByteArrayOutputStream().apply {
                    write("OpusTags".toByteArray()); le32(this, vendor.size); write(vendor); le32(this, 0)
                }.toByteArray()
                page(bytes, listOf(tags), 0L, seq++, 0)
            }
            pending.forEach { granule += samples48k(it) }
            page(bytes, pending, granule, if (last && pending.isEmpty()) seq else seq++, if (last) 0x04 else 0)
            pending.clear(); segs = 0
            out(bytes.toByteArray(), last)
        }
    }

    /** Length of one Opus packet in 48 kHz samples, from its first byte (RFC 6716, 3.1). */
    fun samples48k(packet: ByteArray): Int {
        if (packet.isEmpty()) return 0
        val toc = packet[0].toInt() and 0xFF
        val config = toc shr 3
        val frame = when {
            config < 12 -> intArrayOf(480, 960, 1920, 2880)[config and 3]
            config < 16 -> intArrayOf(480, 960)[config and 1]
            else -> intArrayOf(120, 240, 480, 960)[config and 3]
        }
        val frames = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> if (packet.size > 1) packet[1].toInt() and 0x3F else 1
        }
        return frame * frames
    }

    private fun page(out: ByteArrayOutputStream, packets: List<ByteArray>, granule: Long, seq: Int, flags: Int) {
        val lacing = ByteArrayOutputStream()
        packets.forEach { p ->
            var n = p.size
            while (n >= 255) { lacing.write(255); n -= 255 }
            lacing.write(n)
        }
        val segs = lacing.toByteArray()
        require(segs.size <= 255) { "Too many segments for one Ogg page" }
        val page = ByteArrayOutputStream().apply {
            write("OggS".toByteArray()); write(0); write(flags)
            le64(this, granule); le32(this, SERIAL); le32(this, seq); le32(this, 0)
            write(segs.size); write(segs)
            packets.forEach { write(it) }
        }.toByteArray()
        val crc = crc(page)
        page[22] = crc.toByte(); page[23] = (crc shr 8).toByte()
        page[24] = (crc shr 16).toByte(); page[25] = (crc shr 24).toByte()
        out.write(page)
    }

    private val TABLE = IntArray(256) { i ->
        var r = i shl 24
        repeat(8) { r = if (r and 0x80000000.toInt() != 0) (r shl 1) xor 0x04c11db7 else r shl 1 }
        r
    }

    /** Ogg's CRC-32: polynomial 0x04c11db7, no reflection, starts at 0. */
    internal fun crc(data: ByteArray): Int {
        var c = 0
        for (b in data) c = (c shl 8) xor TABLE[((c ushr 24) xor (b.toInt() and 0xFF)) and 0xFF]
        return c
    }

    private fun le16(o: ByteArrayOutputStream, v: Int) { o.write(v and 0xFF); o.write((v shr 8) and 0xFF) }
    private fun le32(o: ByteArrayOutputStream, v: Int) { for (i in 0 until 4) o.write((v shr (8 * i)) and 0xFF) }
    private fun le64(o: ByteArrayOutputStream, v: Long) { for (i in 0 until 8) o.write(((v shr (8 * i)) and 0xFF).toInt()) }
}
