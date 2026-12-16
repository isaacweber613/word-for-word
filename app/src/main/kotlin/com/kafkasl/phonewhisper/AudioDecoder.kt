package com.kafkasl.phonewhisper

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.util.Log
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteOrder

/**
 * Turns any audio or video file Android can play into the format recordings use: 16 kHz, 16-bit,
 * mono PCM. A video's picture is never decoded; only its sound track is read.
 */
object AudioDecoder {
    const val RATE = 16000

    /**
     * Writes the audio to [pcm], a file and not memory, because an hour of audio is over 100 MB.
     * Throws when the shared file can't be opened, has no audio, or Android can't decode it.
     */
    fun decode(context: Context, uri: Uri, pcm: File) {
        // Read in place first, so a big video isn't copied. Some apps share a stream that can only
        // be read once, front to back, and the decoder needs to jump around in the file; only then
        // is it copied into the app's cache.
        try {
            decode(pcm) { it.setDataSource(context, uri, null) }
            return
        } catch (e: Exception) {
            Log.i("PhoneWhisper", "Reading the shared file in place failed, copying it", e)
        }
        val file = File.createTempFile("shared", null, context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            decode(pcm) { it.setDataSource(file.path) }
        } finally {
            file.delete()
        }
    }

    /** Reads the file [open] points the extractor at and writes its sound to [pcm]. */
    private fun decode(pcm: File, open: (MediaExtractor) -> Unit) {
        // One frame per codec buffer costs a binder round trip per 20 ms of sound: an hour-long
        // recording takes minutes. Feeding a whole input buffer of frames at once cuts that to a
        // fraction (AMR-NB: 4.1 s to 85 ms for 60 s on the emulator). If a decoder doesn't take
        // batches, or gives back less than its own duration says, fall back to one frame each.
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                if (decodeTo(pcm, open, batch = true)) return
            } catch (e: Exception) {
                Log.i("PhoneWhisper", "Batched audio decode failed; decoding one frame at a time", e)
            }
        }
        decodeTo(pcm, open, batch = false)
    }

    /**
     * Reads samples from [open] and writes its sound to [pcm]. With [batch], every codec input
     * buffer holds as many consecutive samples as fit. Returns false when batching made no sense
     * (no track duration to check, or a codec known not to take batches) or gave back too little
     * sound for its length, so the caller tries again one frame at a time.
     */
    private fun decodeTo(pcm: File, open: (MediaExtractor) -> Unit, batch: Boolean): Boolean {
        val extractor = MediaExtractor()
        var started: MediaCodec? = null
        try {
            open(extractor)
            val track = (0 until extractor.trackCount).first {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            val expected = if (batch) {
                try {
                    val duration = format.getLong(MediaFormat.KEY_DURATION)
                    if (duration > 0) duration / 1000 * 32 else 0L
                } catch (e: Exception) { 0L }
            } else 0L
            if (batch && (expected <= 0 || mime.contains("opus") || mime.contains("vorbis"))) return false
            val codec = MediaCodec.createDecoderByType(mime).also { started = it }
            codec.configure(format, null, null, 0)
            codec.start()
            pcm.outputStream().buffered().use { out -> decodeTrack(extractor, codec, out, batch) }
            if (batch && pcm.length() * 10 < expected * 9) {
                Log.i("PhoneWhisper", "Batched decode gave ${pcm.length()} bytes for $expected expected")
                return false
            }
            return true
        } finally {
            try { started?.stop() } catch (_: Exception) {}
            started?.release()
            extractor.release()
        }
    }

    /** Decodes the selected sound track through [codec] into [out]. */
    private fun decodeTrack(extractor: MediaExtractor, codec: MediaCodec, out: OutputStream, batch: Boolean) {
            val info = MediaCodec.BufferInfo()
            var resampler: MonoResampler? = null
            var float = false
            var streamEnded = false
            var eosSent = false
            var outputDone = false

            fun take(o: Int): Boolean {
                if (o < 0) return false
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) { resampler = null; return false }
                val r = resampler ?: codec.outputFormat.let { f ->
                    float = Build.VERSION.SDK_INT >= 24 && f.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        f.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    MonoResampler(f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), f.getInteger(MediaFormat.KEY_SAMPLE_RATE), out)
                        .also { resampler = it }
                }
                val buf = codec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                buf.limit(info.offset + info.size)
                buf.position(info.offset)
                if (float) {
                    val samples = buf.asFloatBuffer()
                    while (samples.hasRemaining()) r.add((samples.get().coerceIn(-1f, 1f) * 32767).toInt())
                } else {
                    val samples = buf.asShortBuffer()
                    while (samples.hasRemaining()) r.add(samples.get().toInt())
                }
                codec.releaseOutputBuffer(o, false)
                return info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            }

            // Poll so feeding frames doesn't wait 10 ms for an output that isn't ready yet.
            // Wait only when neither a buffer nor an input slot is free.
            while (!outputDone) {
                var progressed = false
                if (!eosSent) {
                    val i = codec.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val input = codec.getInputBuffer(i)!!
                        val capacity = input.capacity()
                        var filled = 0
                        var first = -1L
                        while (!streamEnded) {
                            if (batch) {
                                val size = extractor.sampleSize
                                if (size < 0) { streamEnded = true; break }
                                if (size > capacity - filled) break
                            }
                            input.clear()
                            val n = extractor.readSampleData(input, filled)
                            if (n < 0) { streamEnded = true; break }
                            if (first < 0) first = extractor.sampleTime
                            filled += n
                            extractor.advance()
                            if (!batch) break
                            if (filled >= capacity) break
                        }
                        if (filled > 0) {
                            codec.queueInputBuffer(i, 0, filled, first, 0)
                            progressed = true
                        } else if (streamEnded) {
                            codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosSent = true
                            progressed = true
                        } else if (batch) {
                            throw java.io.IOException("Sample larger than the decoder's input buffer")
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 0)
                if (o >= 0) {
                    progressed = true
                    outputDone = take(o)
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    resampler = null
                    progressed = true
                }
                if (!progressed && !outputDone) {
                    val wait = codec.dequeueOutputBuffer(info, 10_000)
                    if (wait >= 0) outputDone = take(wait)
                    else if (wait == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) resampler = null
                }
            }
            resampler?.flush()
    }
}

/**
 * Takes 16-bit samples as a decoder gives them (left, right, left, right, ...), mixes the
 * channels to one and writes 16 kHz samples to [out]. A faster file is slowed by averaging the
 * samples each new one covers; a slower file repeats samples.
 */
internal class MonoResampler(private val channels: Int, sourceRate: Int, private val out: OutputStream) {
    private val step = AudioDecoder.RATE.toDouble() / sourceRate
    private var phase = 0.0
    private var sum = 0L
    private var count = 0
    private var frame = 0
    private var frameFill = 0
    private val bytes = ByteArray(4096)
    private var byteCount = 0

    private fun emit(v: Int) {
        if (byteCount + 2 > bytes.size) {
            out.write(bytes, 0, byteCount)
            byteCount = 0
        }
        bytes[byteCount++] = (v and 0xFF).toByte()
        bytes[byteCount++] = ((v shr 8) and 0xFF).toByte()
    }

    fun add(sample: Int) {
        frame += sample
        if (++frameFill < channels) return
        sum += frame / channels
        count++
        frame = 0
        frameFill = 0
        phase += step
        if (phase < 1.0) return
        val v = (sum / count).toInt()
        while (phase >= 1.0) {
            emit(v)
            phase -= 1.0
        }
        sum = 0
        count = 0
    }

    /** Writes the samples still held in memory to [out]. */
    fun flush() {
        if (byteCount > 0) {
            out.write(bytes, 0, byteCount)
            byteCount = 0
        }
    }
}

/**
 * Cuts a long recording into pieces the speech service accepts (Isaac, 2026-11-11). OpenRouter
 * rejects a request over 25 MB, about 13 minutes of this audio, and its providers stop after 60
 * seconds of work on one request. The phone also holds a piece in memory several times over
 * while sending it. So a piece is about 5 minutes, and it ends at the quietest moment of its
 * last 30 seconds so a word isn't cut in half.
 */
object AudioSplitter {
    private const val SECOND = AudioDecoder.RATE * 2
    private const val PIECE = 5 * 60 * SECOND
    private const val SEARCH = 30 * SECOND
    private const val FRAME = SECOND / 5

    /** How many bytes of [pcm] the piece starting at [start] takes. The last piece can run 30 seconds over. */
    fun pieceSize(pcm: RandomAccessFile, start: Long): Int {
        val remaining = pcm.length() - start
        if (remaining <= PIECE + SEARCH) return remaining.toInt()
        val window = ByteArray(SEARCH)
        pcm.seek(start + PIECE - SEARCH)
        pcm.readFully(window)
        return PIECE - SEARCH + quietest(window)
    }

    /** The middle of the quietest fifth of a second in [pcm], as a byte offset on a sample boundary. */
    internal fun quietest(pcm: ByteArray): Int {
        var best = 0
        var bestEnergy = Long.MAX_VALUE
        var at = 0
        while (at + FRAME <= pcm.size) {
            var energy = 0L
            for (i in at until at + FRAME step 2) {
                val s = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toLong()
                energy += s * s
            }
            if (energy < bestEnergy) {
                bestEnergy = energy
                best = at
            }
            at += FRAME
        }
        return best + FRAME / 2
    }
}
