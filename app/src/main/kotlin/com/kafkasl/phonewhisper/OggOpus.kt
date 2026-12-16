package com.kafkasl.phonewhisper

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread

/**
 * Shrinks a recording before it's uploaded (Isaac, 2026-11-19: "It should be as fast as
 * possible"). A 14-second WAV is 440 KB; as Ogg Opus it's about 38 KB, so it reaches the server
 * quickly even on a weak phone signal. Tested that day: MAI-Transcribe 2, GPT Transcribe,
 * Voxtral Mini Transcribe 3 and Scribe v2 on OpenRouter all accept "ogg". Android's encoder makes
 * the Opus audio and [OggWriter] wraps it, so the app doesn't grow. Needs Android 10; older
 * phones send WAV.
 *
 * Dictation compresses while you speak ([Stream]): compressing a 13.7 s recording after the stop
 * took 1.4 s on the emulator and about 7 s on Isaac's Pixel in 0.9.7 and 0.9.8, so now only the
 * last fraction of a second is left when you stop. Shared files and retries use [encode].
 */
object OggOpus {
    private const val TAG = "PhoneWhisper"
    private const val RATE = 16000
    /** Recordings sent for transcription; see bench/README.md for the bitrate tests behind it. */
    const val BIT_RATE = 24000
    /** The most microphone audio held while the encoder stalls: 5 s of 16 kHz 16-bit PCM (see Stream). */
    private const val MAX_QUEUED_BYTES = 5 * RATE * 2

    /** Bounds concurrent MediaCodec Opus encoders to the phone's cores (the codec allows many more). */
    private val encoderSlots = java.util.concurrent.Semaphore(
        Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    )

    /** [wav] is 16 kHz, 16-bit mono with a 44-byte header, as WavWriter makes it. Null on failure. */
    fun encode(wav: ByteArray, bitRate: Int = BIT_RATE): ByteArray? {
        if (Build.VERSION.SDK_INT < 29 || wav.size <= 44) return null
        var held = false
        val out = ByteArrayOutputStream()
        return try {
            encoderSlots.acquire()
            held = true
            // Async callbacks avoid polling the codec for each of its 50 packets a second (1.02 s
            // instead of 1.6 s for 60 s on the emulator).
            val encoder = AsyncEncoder(bitRate) { bytes, _ -> out.write(bytes) }
            if (encoder.run(wav, 44, wav.size - 44)) out.toByteArray() else null
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't compress the recording; sending WAV", e)
            null
        } finally {
            if (held) encoderSlots.release()
        }
    }

    /** Combine shared audio in order without holding a whole recording in memory. */
    fun encodeFiles(files: List<File>, destination: File): Boolean {
        if (Build.VERSION.SDK_INT < 29) return false
        var held = false
        return try {
            encoderSlots.acquire()
            held = true
            destination.outputStream().buffered().use { out ->
                val encoder = Encoder(BIT_RATE) { bytes, _ -> out.write(bytes) }
                try {
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    for (file in files) file.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            encoder.feed(buffer, 0, n)
                        }
                    }
                    encoder.finish()
                } finally { encoder.release() }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't compress shared audio; saving WAV", e)
            false
        } finally {
            if (held) encoderSlots.release()
        }
    }

    /**
     * Compresses 16 kHz, 16-bit mono audio as it is recorded, on its own thread. Call [write] with
     * each piece from the microphone, then [finish] once, or [cancel] to throw it away.
     *
     * With a [gate], only what it lets through is compressed: long pauses are cut down to the
     * quiet it keeps around speech (SpeechGate), so less audio is uploaded and transcribed.
     * [pages] gets the Ogg file a page at a time as it is made, on this stream's thread, so it can
     * be uploaded while the person is still talking (CloudTranscription.Take).
     */
    class Stream private constructor(
        private val bitRate: Int,
        private val gate: SpeechGate?,
        private val pages: ((ByteArray, Boolean) -> Unit)?,
    ) {
        private val queue = LinkedBlockingQueue<ByteArray>()
        private val end = ByteArray(0)
        private val file = ByteArrayOutputStream()
        @Volatile private var result: ByteArray? = null
        @Volatile private var canceled = false
        /** Samples compressed: all of them, or only what the gate let through. */
        @Volatile var samplesKept = 0L; private set

        /*
         * The microphone's pieces wait here for the encoder, which keeps up with real time. Should it stall
         * (a busy phone, the codec's first frames), [write] waits instead of piling up microphone audio in
         * memory: at most [MAX_QUEUED_BYTES] (5 s of 16 kHz 16-bit PCM) is ever held. If the encoder stopped
         * for good, writes are dropped (the take then fails to compress, and goes as WAV).
         */
        private val lock = Object()
        private var queuedBytes = 0
        private var stopped = false

        private fun enqueue(piece: ByteArray) {
            synchronized(lock) {
                while (!stopped && queuedBytes > 0 && queuedBytes + piece.size > MAX_QUEUED_BYTES) {
                    lock.wait(1000)
                }
                if (stopped) return
                queuedBytes += piece.size
            }
            queue.put(piece)
        }

        private fun take(): ByteArray {
            val piece = queue.take()
            synchronized(lock) {
                queuedBytes = (queuedBytes - piece.size).coerceAtLeast(0)
                lock.notifyAll()
            }
            return piece
        }

        init { thread(name = "opus-stream", block = ::encodeStream) }

        private fun encodeStream() {
            var encoder: Encoder? = null
            try {
                val e = Encoder(bitRate) { bytes, last ->
                    file.write(bytes)
                    if (!canceled) pages?.invoke(bytes, last)
                }
                encoder = e
                fun feed(pcm: ByteArray) { e.feed(pcm, 0, pcm.size); samplesKept += pcm.size / 2 }
                while (true) {
                    val piece = take()
                    if (piece === end) break
                    if (gate == null) feed(piece)
                    else for (ev in gate.feed(piece, piece.size)) if (ev is SpeechGate.Audio) feed(ev.pcm)
                }
                if (!canceled) {
                    if (gate != null) for (ev in gate.finish()) if (ev is SpeechGate.Audio) feed(ev.pcm)
                    if (e.finish()) result = file.toByteArray()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't compress while recording; compressing after", e)
            } finally {
                // Publish the finished file immediately. Codec shutdown may block on Android.
                synchronized(lock) { stopped = true; lock.notifyAll() }
                encoder?.release()
            }
        }

        fun write(pcm: ByteArray, n: Int) { enqueue(pcm.copyOf(n)) }

        /**
         * Waits for the last pieces and returns the whole Ogg file, or null if compressing failed or
         * the gate let nothing through (it heard no speech). The last page goes to [pages] first.
         */
        fun finish(): ByteArray? = synchronized(lock) {
            queue.put(end)
            while (!stopped) lock.wait()
            result
        }

        fun cancel() {
            canceled = true
            synchronized(lock) { stopped = true; queuedBytes = 0; lock.notifyAll() }
            queue.clear()
            queue.put(end)
        }

        companion object {
            /** Null on phones older than Android 10, which send WAV. */
            fun start(bitRate: Int = BIT_RATE, gate: SpeechGate? = null, pages: ((ByteArray, Boolean) -> Unit)? = null): Stream? =
                if (Build.VERSION.SDK_INT >= 29) Stream(bitRate, gate, pages) else null
        }
    }

    /**
     * The same as [Encoder] for a whole buffer already in memory, using MediaCodec's async
     * callbacks and a dedicated looper instead of polling. Fewer calls per packet and no busy
     * waits while waiting for the last packets.
     */
    private class AsyncEncoder(bitRate: Int, out: (ByteArray, Boolean) -> Unit) {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        private val pages = OggWriter.Pages(RATE, 1, out)
        private var packets = 0
        private var bytes = 0L
        private var samples = 0L

        init {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1)
                .apply { setInteger(MediaFormat.KEY_BIT_RATE, bitRate) }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }

        fun run(wav: ByteArray, from: Int, length: Int): Boolean {
            val done = CountDownLatch(1)
            val thread = HandlerThread("opus-encode").apply { start() }
            val end = from + length
            var offset = from
            var eosQueued = false
            var error: Throwable? = null
            codec.setCallback(object : MediaCodec.Callback() {
                override fun onInputBufferAvailable(mc: MediaCodec, index: Int) {
                    try {
                        if (eosQueued) return
                        val buf = mc.getInputBuffer(index)!!
                        buf.clear()
                        if (offset >= end) {
                            mc.queueInputBuffer(index, 0, 0, samples * 1_000_000L / RATE, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                            return
                        }
                        val n = minOf(buf.remaining(), end - offset)
                        buf.put(wav, offset, n)
                        mc.queueInputBuffer(index, 0, n, samples * 1_000_000L / RATE, 0)
                        offset += n
                        samples += n / 2
                    } catch (t: Throwable) {
                        error = t
                        done.countDown()
                    }
                }

                override fun onOutputBufferAvailable(mc: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                    try {
                        val buf = mc.getOutputBuffer(index)!!
                        if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            val p = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.get(p)
                            pages.add(p)
                            packets++
                            bytes += p.size
                        }
                        mc.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            pages.finish()
                            done.countDown()
                        }
                    } catch (t: Throwable) {
                        error = t
                        done.countDown()
                    }
                }

                override fun onOutputFormatChanged(mc: MediaCodec, format: MediaFormat) {
                    // csd-1 is the encoder's delay in nanoseconds (Android's Opus codec-specific data).
                    format.getByteBuffer("csd-1")?.let { b ->
                        if (b.remaining() >= 8) {
                            val ns = b.duplicate().order(ByteOrder.LITTLE_ENDIAN).long
                            if (ns in 1..1_000_000_000L) pages.preSkip = (ns * 48_000 / 1_000_000_000L).toInt()
                        }
                    }
                }

                override fun onError(mc: MediaCodec, e: MediaCodec.CodecException) {
                    error = e
                    done.countDown()
                }
            }, Handler(thread.looper))
            try {
                codec.start()
                done.await()
                error?.let { throw IllegalStateException(it) }
                return packets > 0 && bytes < samples
            } finally {
                try { codec.stop() } catch (_: Exception) {}
                try { codec.release() } catch (_: Exception) {}
                thread.quitSafely()
            }
        }
    }

    /** Feeds audio to Android's Opus encoder and hands Ogg pages to [out] as they fill (OggWriter.Pages). */
    private class Encoder(bitRate: Int, out: (ByteArray, Boolean) -> Unit) {
        private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        private val info = MediaCodec.BufferInfo()
        private val pages = OggWriter.Pages(RATE, 1, out)
        private var packets = 0
        private var bytes = 0L
        private var samples = 0L

        init {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, RATE, 1)
                .apply { setInteger(MediaFormat.KEY_BIT_RATE, bitRate) }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        }

        fun feed(pcm: ByteArray, from: Int, length: Int) {
            var offset = from
            val end = from + length
            while (offset < end) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    val buf = codec.getInputBuffer(i)!!
                    buf.clear()
                    val n = minOf(buf.remaining(), end - offset) and 1.inv()
                    if (n <= 0) { codec.queueInputBuffer(i, 0, 0, pts(), 0); break }
                    buf.put(pcm, offset, n)
                    codec.queueInputBuffer(i, 0, n, pts(), 0)
                    offset += n
                    samples += n / 2
                }
                drain(wait = false)
            }
        }

        /** Sends the last page. False when something went wrong and the file shouldn't be used. */
        fun finish(): Boolean {
            while (true) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) { codec.queueInputBuffer(i, 0, 0, pts(), MediaCodec.BUFFER_FLAG_END_OF_STREAM); break }
                drain(wait = false)
            }
            while (!drain(wait = true)) { /* the last packets */ }
            pages.finish()
            // Something went wrong if it isn't much smaller than the WAV (2 bytes a sample); send the WAV then.
            return packets > 0 && bytes < samples
        }

        fun release() {
            try { codec.stop() } catch (_: Exception) {}
            try { codec.release() } catch (_: Exception) {}
        }

        private fun pts() = samples * 1_000_000L / RATE

        /**
         * Takes every packet that's ready. Waits only when [wait] (all audio is in): 0.9.7 and 0.9.8
         * waited 10 ms after every slice, which added 0.57 s per second of audio. True at the end.
         */
        private fun drain(wait: Boolean): Boolean {
            while (true) {
                val o = codec.dequeueOutputBuffer(info, if (wait) 10_000 else 0)
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) return false
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // csd-1 is the encoder's delay in nanoseconds (Android's Opus codec-specific data).
                    codec.outputFormat.getByteBuffer("csd-1")?.let { b ->
                        if (b.remaining() >= 8) {
                            val ns = b.duplicate().order(ByteOrder.LITTLE_ENDIAN).long
                            if (ns in 1..1_000_000_000L) pages.preSkip = (ns * 48_000 / 1_000_000_000L).toInt()
                        }
                    }
                } else if (o >= 0) {
                    val out = codec.getOutputBuffer(o)!!
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (!config && info.size > 0) {
                        val p = ByteArray(info.size)
                        out.position(info.offset)
                        out.get(p)
                        pages.add(p)
                        packets++
                        bytes += p.size
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }
}
