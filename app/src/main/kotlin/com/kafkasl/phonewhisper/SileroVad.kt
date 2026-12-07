package com.kafkasl.phonewhisper

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.math.exp
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Silero VAD v6 (github.com/snakers4/silero-vad, MIT license), the speech detector OpenRouter's
 * guide suggests, written out in Kotlin so the app needs no ONNX Runtime (which would add several
 * megabytes to every download). Checked against onnxruntime on the app's speech test clip
 * (SileroVadTest).
 *
 * Its weights (1.2 MB, models/silero-vad-v6.bin in this repository, taken from the ONNX file
 * faster-whisper ships) are downloaded when "Live transcription" is turned on, or in the background
 * at the first dictation, which uses them to cut long pauses (CloudTranscription.Take). They stay
 * out of the app download, which would grow by half (2.4 MB).
 */
class SileroVad(private val w: Weights) {
    /** The model's numbers, in the order models/silero-vad-v6.bin stores them. Shared by every recording. */
    class Weights(bytes: ByteArray) {
        private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        private fun next(n: Int) = FloatArray(n).also { buf.get(it) }
        val basis = next(258 * 256)
        val conv0 = next(128 * 129 * 3); val bias0 = next(128)
        val conv1 = next(64 * 128 * 3); val bias1 = next(64)
        val conv2 = next(64 * 64 * 3); val bias2 = next(64)
        val conv3 = next(128 * 64 * 3); val bias3 = next(128)
        val lstmW = next(512 * 128); val lstmR = next(512 * 128); val lstmB = next(1024)
        val outW = next(128); val outB = next(1)
        init { require(!buf.hasRemaining()) { "Wrong Silero weights file" } }
    }

    companion object {
        const val FRAME = 512
        private const val CONTEXT = 64
        const val FILE_NAME = "silero-vad-v6.bin"
        private const val SHA256 = "ffa2ebcab0227dd3d8e027d0cb7505a661f58f7e062563cf05959a650db34c72"
        private const val URL =
            "https://raw.githubusercontent.com/isaacweber613/word-for-word/main/models/$FILE_NAME"

        @Volatile private var loaded: Weights? = null

        private fun file(context: Context) = File(context.filesDir, FILE_NAME)

        fun downloaded(context: Context) = file(context).exists()

        /** The weights, once downloaded; null when they aren't on the phone. Reads the file the first time. */
        fun weights(context: Context): Weights? {
            loaded?.let { return it }
            val f = file(context)
            if (!f.exists()) return null
            return try { Weights(f.readBytes()).also { loaded = it } } catch (e: Exception) { f.delete(); null }
        }

        @Volatile private var downloading = false

        /**
         * Downloads the weights in the background if they aren't here yet: a dictation take without
         * them is sent with its pauses (CloudTranscription.Take), the next one is trimmed.
         */
        fun downloadSoon(context: Context) {
            if (downloading || downloaded(context)) return
            downloading = true
            val app = context.applicationContext
            kotlin.concurrent.thread { try { download(app) } finally { downloading = false } }
        }

        /** Downloads the weights (blocking; call off the main thread). Null when done, or what went wrong. */
        fun download(context: Context): String? {
            if (downloaded(context)) return null
            return try {
                val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
                client.newCall(Request.Builder().url(URL).build()).execute().use { r ->
                    if (!r.isSuccessful) return "Download failed (error ${r.code})."
                    val bytes = r.body?.bytes() ?: return "Download failed."
                    val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                    if (sha != SHA256) return "The download was damaged. Try again."
                    val tmp = File(context.filesDir, "$FILE_NAME.part")
                    tmp.writeBytes(bytes)
                    if (!tmp.renameTo(file(context))) return "Couldn't save the download."
                    null
                }
            } catch (e: Exception) {
                "No connection. Try again."
            }
        }
    }

    // State carried from one frame to the next.
    private val h = FloatArray(128)
    private val c = FloatArray(128)
    private val x = FloatArray(640)

    // Work space, reused every frame.
    private val stft = FloatArray(258)
    private val mag = FloatArray(129 * 4)
    private val e0 = FloatArray(128 * 4)
    private val e1 = FloatArray(64 * 2)
    private val e2 = FloatArray(64)
    private val e3 = FloatArray(128)
    private val gates = FloatArray(512)

    /** How likely [FRAME] samples (16 kHz, -1 to 1) are speech, from 0 to 1. Frames must come in order. */
    fun probability(frame: FloatArray): Float {
        // The previous frame's last 64 samples, this frame, then 64 mirrored samples (as the model's own padding does).
        System.arraycopy(x, FRAME, x, 0, CONTEXT)
        System.arraycopy(frame, 0, x, CONTEXT, FRAME)
        for (j in 0 until CONTEXT) x[CONTEXT + FRAME + j] = x[CONTEXT + FRAME - 2 - j]

        // Short-time spectrum: 4 windows of 256 samples, 128 apart; 129 frequencies each.
        for (t in 0 until 4) {
            val off = t * 128
            for (ch in 0 until 258) {
                var s = 0f
                val b = ch * 256
                for (k in 0 until 256) s += w.basis[b + k] * x[off + k]
                stft[ch] = s
            }
            for (f in 0 until 129) mag[f * 4 + t] = sqrt(stft[f] * stft[f] + stft[129 + f] * stft[129 + f])
        }
        conv(mag, 129, 4, w.conv0, w.bias0, 128, 1, e0)
        conv(e0, 128, 4, w.conv1, w.bias1, 64, 2, e1)
        conv(e1, 64, 2, w.conv2, w.bias2, 64, 2, e2)
        conv(e2, 64, 1, w.conv3, w.bias3, 128, 1, e3)

        // One LSTM step; ONNX's gate order is input, output, forget, cell.
        for (r in 0 until 512) {
            var g = w.lstmB[r] + w.lstmB[512 + r]
            val o = r * 128
            for (j in 0 until 128) g += w.lstmW[o + j] * e3[j] + w.lstmR[o + j] * h[j]
            gates[r] = g
        }
        for (j in 0 until 128) {
            c[j] = sigmoid(gates[256 + j]) * c[j] + sigmoid(gates[j]) * tanh(gates[384 + j])
            h[j] = sigmoid(gates[128 + j]) * tanh(c[j])
        }
        var out = w.outB[0]
        for (j in 0 until 128) out += w.outW[j] * maxOf(h[j], 0f)
        return sigmoid(out)
    }

    /** Conv1d with kernel 3, padding 1, then ReLU. [input] is [cin] rows of [t] values. */
    private fun conv(input: FloatArray, cin: Int, t: Int, weight: FloatArray, bias: FloatArray, cout: Int, stride: Int, out: FloatArray) {
        val tOut = (t - 1) / stride + 1
        for (o in 0 until cout) {
            for (to in 0 until tOut) {
                var s = bias[o]
                for (i in 0 until cin) {
                    val wb = (o * cin + i) * 3
                    val ib = i * t
                    for (k in 0 until 3) {
                        val ti = to * stride + k - 1
                        if (ti in 0 until t) s += weight[wb + k] * input[ib + ti]
                    }
                }
                out[o * tOut + to] = maxOf(s, 0f)
            }
        }
    }

    private fun sigmoid(v: Float) = 1f / (1f + exp(-v))
}
